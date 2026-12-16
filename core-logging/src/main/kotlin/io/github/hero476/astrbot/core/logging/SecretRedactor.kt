package io.github.hero476.astrbot.core.logging

object SecretRedactor {
    private val authorization = Regex("""(?i)(authorization\s*[:=]\s*)(?:bearer\s+)?\S+""")
    private val bearer = Regex("""(?i)(\bbearer\s+)[A-Za-z0-9._\-+/=]{8,}""")
    private val keyValue = Regex(
        """(?i)((?:password|passwd|pwd|token|secret|api[_-]?key|access[_-]?token)\s*[:=]\s*)\S+""",
    )

    fun redact(text: String): String {
        var result = authorization.replace(text) { "${it.groupValues[1]}***" }
        result = bearer.replace(result) { "${it.groupValues[1]}***" }
        result = keyValue.replace(result) { "${it.groupValues[1]}***" }
        return result
    }
}
