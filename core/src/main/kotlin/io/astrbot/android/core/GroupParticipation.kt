package io.astrbot.android.core

enum class GroupReplyMode(val storage: String, val label: String) {
    /** Default for all groups: judge whether to reply before speaking. */
    SMART("smart", "智能参与"),
    /** Only @ and wake prefixes use AstrBot's normal pipeline. */
    MENTION_ONLY("mention_only", "仅@回复"),
}

/**
 * Per-group smart participation settings. Defaults are deliberately enabled and loose:
 * smart mode on, no cooldown, 30 replies per hour as a runaway guard only.
 */
data class GroupParticipationRule(
    val mode: GroupReplyMode = GroupReplyMode.SMART,
    val hourlyLimit: Int = DEFAULT_HOURLY_LIMIT,
    val cooldownSeconds: Int = 0,
) {
    companion object {
        const val DEFAULT_HOURLY_LIMIT = 30
        const val UNLIMITED_HOURLY = 0
        val HOURLY_OPTIONS = listOf(10, 30, 60, 120, UNLIMITED_HOURLY)
        val COOLDOWN_OPTIONS = listOf(0, 30, 60, 120, 300)

        fun hourlyLabel(value: Int): String = if (value <= 0) "不限" else "每小时 $value 条"
        fun cooldownLabel(value: Int): String = if (value <= 0) "无冷却" else "冷却 ${value} 秒"

        fun normalize(
            mode: String?,
            hourlyLimit: Int?,
            cooldownSeconds: Int?,
        ): GroupParticipationRule = GroupParticipationRule(
            mode = GroupReplyMode.entries.firstOrNull { it.storage == mode } ?: GroupReplyMode.SMART,
            hourlyLimit = hourlyLimit?.takeIf { it >= 0 } ?: DEFAULT_HOURLY_LIMIT,
            cooldownSeconds = cooldownSeconds?.coerceAtLeast(0) ?: 0,
        )
    }
}
