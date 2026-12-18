package io.astrbot.android.core

/**
 * Strips API keys / tokens / passwords from configuration JSON before it is written into a
 * portable backup archive. The archive metadata must be computed from the returned bytes.
 */
object BackupSanitizer {
    fun shouldSanitize(name: String): Boolean =
        name == "astrbot/data/cmd_config.json" ||
            (name.startsWith("astrbot/data/config/") && name.endsWith(".json"))

    fun sanitizeJsonBytes(input: ByteArray): ByteArray {
        val text = input.toString(Charsets.UTF_8).removePrefix("\uFEFF").trim()
        require(text.isNotEmpty()) { "empty json document" }
        val parser = Parser(text)
        val value = parser.parseValue()
        parser.skipWhitespace()
        require(parser.atEnd()) { "trailing data in json document" }
        val out = StringBuilder()
        write(redact(value), out)
        return out.toString().toByteArray(Charsets.UTF_8)
    }

    private sealed interface Value {
        data class Obj(val values: LinkedHashMap<String, Value>) : Value
        data class Arr(val values: MutableList<Value>) : Value
        data class Str(val value: String) : Value
        data class Num(val raw: String) : Value
        data class Bool(val value: Boolean) : Value
        data object Null : Value
    }

    // Field names are matched case-insensitively and by substring on their normalized
    // alphanumeric form, so camelCase/snake_case/kebab-case variants are all covered:
    // key, apiKey, api_key, x-api-key, accessToken, access_token, client_secret,
    // weixin_oc_token, Authorization, Password, etc.
    private val sensitiveFieldFragments = listOf(
        "key",
        "token",
        "secret",
        "password",
        "authorization",
        "cookie",
    )

    private fun isSensitiveField(name: String): Boolean {
        val normalized = name.lowercase().filter { it.isLetterOrDigit() }
        return sensitiveFieldFragments.any { normalized.contains(it) }
    }

    private fun blanked(value: Value): Value = when (value) {
        is Value.Arr -> Value.Arr(mutableListOf())
        is Value.Obj -> Value.Obj(LinkedHashMap())
        is Value.Str -> Value.Str("")
        else -> Value.Null
    }

    private fun redact(value: Value): Value = when (value) {
        is Value.Obj -> {
            val result = LinkedHashMap<String, Value>()
            for ((k, v) in value.values) {
                // This also handles custom_headers: sensitive headers (Authorization, x-api-key,
                // X-...-Token, Cookie, etc.) are cleared while unrelated headers are preserved.
                result[k] = if (isSensitiveField(k)) blanked(v) else redact(v)
            }
            Value.Obj(result)
        }

        is Value.Arr -> Value.Arr(value.values.mapTo(mutableListOf()) { redact(it) })
        else -> value
    }

    private fun write(value: Value, out: StringBuilder) {
        when (value) {
            is Value.Obj -> {
                out.append('{')
                var first = true
                for ((k, v) in value.values) {
                    if (!first) out.append(',')
                    first = false
                    writeString(k, out)
                    out.append(':')
                    write(v, out)
                }
                out.append('}')
            }

            is Value.Arr -> {
                out.append('[')
                value.values.forEachIndexed { index, item ->
                    if (index > 0) out.append(',')
                    write(item, out)
                }
                out.append(']')
            }

            is Value.Str -> writeString(value.value, out)
            is Value.Num -> out.append(value.raw)
            is Value.Bool -> out.append(if (value.value) "true" else "false")
            Value.Null -> out.append("null")
        }
    }

    private fun writeString(value: String, out: StringBuilder) {
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (ch.code < 0x20) out.append("\\u%04x".format(ch.code)) else out.append(ch)
            }
        }
        out.append('"')
    }

    private class Parser(private val text: String) {
        var pos = 0

        fun atEnd(): Boolean = pos >= text.length

        fun skipWhitespace() {
            while (pos < text.length && text[pos].isWhitespace()) pos++
        }

        fun parseValue(): Value {
            skipWhitespace()
            require(pos < text.length) { "unexpected end of json" }
            return when (val ch = text[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> Value.Str(parseString())
                't' -> { expectLiteral("true"); Value.Bool(true) }
                'f' -> { expectLiteral("false"); Value.Bool(false) }
                'n' -> { expectLiteral("null"); Value.Null }
                else -> parseNumber(ch)
            }
        }

        private fun parseObject(): Value.Obj {
            pos++ // {
            val map = LinkedHashMap<String, Value>()
            skipWhitespace()
            if (peek('}')) {
                pos++
                return Value.Obj(map)
            }
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(':')
                map[key] = parseValue()
                skipWhitespace()
                if (peek('}')) {
                    pos++
                    return Value.Obj(map)
                }
                expect(',')
            }
        }

        private fun parseArray(): Value.Arr {
            pos++ // [
            val values = mutableListOf<Value>()
            skipWhitespace()
            if (peek(']')) {
                pos++
                return Value.Arr(values)
            }
            while (true) {
                values += parseValue()
                skipWhitespace()
                if (peek(']')) {
                    pos++
                    return Value.Arr(values)
                }
                expect(',')
            }
        }

        private fun parseString(): String {
            expect('"')
            val out = StringBuilder()
            while (pos < text.length) {
                val ch = text[pos++]
                when (ch) {
                    '"' -> return out.toString()
                    '\\' -> {
                        require(pos < text.length) { "unterminated escape" }
                        when (val esc = text[pos++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                require(pos + 4 <= text.length) { "bad unicode escape" }
                                val hex = text.substring(pos, pos + 4)
                                pos += 4
                                out.append(hex.toInt(16).toChar())
                            }
                            else -> error("unsupported escape \\$esc")
                        }
                    }
                    else -> out.append(ch)
                }
            }
            error("unterminated string")
        }

        private fun parseNumber(first: Char): Value.Num {
            val start = pos
            require(first == '-' || first.isDigit()) { "unexpected character '$first'" }
            pos++
            while (pos < text.length && (text[pos].isDigit() || text[pos] in ".eE+-")) pos++
            return Value.Num(text.substring(start, pos))
        }

        private fun expectLiteral(literal: String) {
            require(text.startsWith(literal, pos)) { "expected $literal" }
            pos += literal.length
        }

        private fun expect(ch: Char) {
            require(pos < text.length && text[pos] == ch) { "expected '$ch' at $pos" }
            pos++
        }

        private fun peek(ch: Char): Boolean = pos < text.length && text[pos] == ch
    }
}
