package io.astrbot.android.core

/** Numeric semantic-version comparison for update tags such as "v1.0.7" / "1.0.7-phase0". */
object CompanionVersion {
    fun compare(left: String, right: String): Int? {
        val a = parse(left) ?: return null
        val b = parse(right) ?: return null
        val size = maxOf(a.size, b.size)
        for (i in 0 until size) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return if (x > y) 1 else -1
        }
        return 0
    }

    fun isNewer(latest: String, current: String): Boolean = (compare(latest, current) ?: 0) > 0

    private fun parse(raw: String): List<Int>? {
        val value = raw.trim().removePrefix("v").removePrefix("V").substringBefore('-').substringBefore('+')
        if (value.isBlank()) return null
        return value.split('.').map { segment ->
            val digits = segment.takeWhile { it.isDigit() }
            if (digits.isBlank()) return null
            digits.toIntOrNull() ?: return null
        }
    }
}
