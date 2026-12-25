package io.astrbot.android.core

/** Account protection presets; conservative is the default for all new installs. */
enum class AccountProtectionMode(val storage: String, val label: String) {
    STANDARD("standard", "标准"),
    CONSERVATIVE("conservative", "保守"),
    CUSTOM("custom", "自定义"),
    ;

    companion object {
        fun fromStorage(value: String?): AccountProtectionMode =
            entries.firstOrNull { it.storage == value?.trim()?.lowercase() } ?: CONSERVATIVE
    }
}

data class AccountProtectionLimits(
    val sendDelayMinSeconds: Int = 2,
    val sendDelayMaxSeconds: Int = 6,
    val sessionMinIntervalSeconds: Int = 9,
    val minuteLimit: Int = 6,
    val hourLimit: Int = 40,
    val dayLimit: Int = 200,
    val groupHourLimit: Int = 8,
    val groupDayLimit: Int = 30,
    val privateRecentDays: Int = 7,
    val strangerCooldownSeconds: Int = 120,
    val maxReplyChars: Int = 500,
    val quietStartHour: Int = 23,
    val quietEndHour: Int = 7,
    val newAccountMode: Boolean = true,
    val blockLinks: Boolean = true,
    val blockQr: Boolean = true,
    val blockPhone: Boolean = true,
    val blockDuplicate: Boolean = true,
    val blockMedia: Boolean = true,
    val noReplyWindowSeconds: Int = 600,
    val proactiveStopAfter: Int = 2,
    val proactivePauseSeconds: Int = 3600,
    val abnormalCooldownSeconds: Int = 1800,
) {
    companion object {
        const val DEFAULT_SEND_DELAY_MIN_SECONDS = 2
        const val DEFAULT_SEND_DELAY_MAX_SECONDS = 6
        const val DEFAULT_SESSION_MIN_INTERVAL_SECONDS = 9
        const val DEFAULT_MINUTE_LIMIT = 6
        const val DEFAULT_HOUR_LIMIT = 40
        const val DEFAULT_DAY_LIMIT = 200
        const val DEFAULT_GROUP_HOUR_LIMIT = 8
        const val DEFAULT_GROUP_DAY_LIMIT = 30
        const val DEFAULT_PRIVATE_RECENT_DAYS = 7
        const val DEFAULT_STRANGER_COOLDOWN_SECONDS = 120
        const val DEFAULT_MAX_REPLY_CHARS = 500
        const val DEFAULT_QUIET_START_HOUR = 23
        const val DEFAULT_QUIET_END_HOUR = 7
        const val DEFAULT_NO_REPLY_WINDOW_SECONDS = 600
        const val DEFAULT_PROACTIVE_STOP_AFTER = 2
        const val DEFAULT_PROACTIVE_PAUSE_SECONDS = 3600
        const val DEFAULT_ABNORMAL_COOLDOWN_SECONDS = 1800

        fun conservative(): AccountProtectionLimits = AccountProtectionLimits()

        fun standard(): AccountProtectionLimits = AccountProtectionLimits(
            sendDelayMinSeconds = 1,
            sendDelayMaxSeconds = 3,
            sessionMinIntervalSeconds = 4,
            minuteLimit = 15,
            hourLimit = 120,
            dayLimit = 600,
            groupHourLimit = 30,
            groupDayLimit = 120,
            privateRecentDays = 30,
            strangerCooldownSeconds = 30,
            maxReplyChars = 1200,
            quietStartHour = DEFAULT_QUIET_START_HOUR,
            quietEndHour = DEFAULT_QUIET_END_HOUR,
            newAccountMode = false,
            blockLinks = true,
            blockQr = true,
            blockPhone = true,
            blockDuplicate = true,
            blockMedia = true,
            noReplyWindowSeconds = DEFAULT_NO_REPLY_WINDOW_SECONDS,
            proactiveStopAfter = DEFAULT_PROACTIVE_STOP_AFTER,
            proactivePauseSeconds = DEFAULT_PROACTIVE_PAUSE_SECONDS,
            abnormalCooldownSeconds = 600,
        )

        fun forMode(mode: AccountProtectionMode, custom: AccountProtectionLimits = conservative()): AccountProtectionLimits =
            when (mode) {
                AccountProtectionMode.STANDARD -> standard()
                AccountProtectionMode.CONSERVATIVE -> conservative()
                AccountProtectionMode.CUSTOM -> normalize(custom)
            }

        fun normalize(value: AccountProtectionLimits): AccountProtectionLimits {
            val delayMin = value.sendDelayMinSeconds.coerceIn(0, 60)
            val delayMax = value.sendDelayMaxSeconds.coerceIn(delayMin, 120)
            return value.copy(
                sendDelayMinSeconds = delayMin,
                sendDelayMaxSeconds = delayMax,
                sessionMinIntervalSeconds = value.sessionMinIntervalSeconds.coerceIn(0, 600),
                minuteLimit = value.minuteLimit.coerceIn(0, 10_000),
                hourLimit = value.hourLimit.coerceIn(0, 100_000),
                dayLimit = value.dayLimit.coerceIn(0, 1_000_000),
                groupHourLimit = value.groupHourLimit.coerceIn(0, 10_000),
                groupDayLimit = value.groupDayLimit.coerceIn(0, 100_000),
                privateRecentDays = value.privateRecentDays.coerceIn(1, 365),
                strangerCooldownSeconds = value.strangerCooldownSeconds.coerceIn(0, 3600),
                maxReplyChars = value.maxReplyChars.coerceIn(20, 5000),
                quietStartHour = value.quietStartHour.coerceIn(0, 23),
                quietEndHour = value.quietEndHour.coerceIn(0, 23),
                noReplyWindowSeconds = value.noReplyWindowSeconds.coerceIn(30, 3600),
                proactiveStopAfter = value.proactiveStopAfter.coerceIn(1, 10),
                proactivePauseSeconds = value.proactivePauseSeconds.coerceIn(60, 86_400),
                abnormalCooldownSeconds = value.abnormalCooldownSeconds.coerceIn(60, 86_400),
            )
        }
    }
}

object AccountProtectionPolicy {
    const val NEW_ACCOUNT_HALF_DAYS = 3
    const val NEW_ACCOUNT_RAMP_DAYS = 7

    fun newAccountDay(firstUsedAtSeconds: Long, nowSeconds: Long): Int {
        if (firstUsedAtSeconds <= 0L) return 1
        val age = (nowSeconds - firstUsedAtSeconds).coerceAtLeast(0L)
        return ((age / 86_400L) + 1L).toInt()
    }

    /** First 3 days 50%, days 4-7 75%, afterwards 100%. */
    fun newAccountFactor(firstUsedAtSeconds: Long, nowSeconds: Long, enabled: Boolean): Double {
        if (!enabled || firstUsedAtSeconds <= 0L) return 1.0
        val age = (nowSeconds - firstUsedAtSeconds).coerceAtLeast(0L)
        return when {
            age < NEW_ACCOUNT_HALF_DAYS * 86_400L -> 0.5
            age < NEW_ACCOUNT_RAMP_DAYS * 86_400L -> 0.75
            else -> 1.0
        }
    }

    fun effectiveLimit(limit: Int, factor: Double): Int {
        if (limit <= 0) return 0
        return (limit * factor).toInt().coerceAtLeast(1)
    }

    fun isQuietHour(hour: Int, startHour: Int, endHour: Int): Boolean {
        if (startHour == endHour) return false
        return if (startHour < endHour) hour in startHour until endHour
        else hour >= startHour || hour < endHour
    }

    fun effectiveLimits(limits: AccountProtectionLimits, factor: Double): AccountProtectionLimits = limits.copy(
        minuteLimit = effectiveLimit(limits.minuteLimit, factor),
        hourLimit = effectiveLimit(limits.hourLimit, factor),
        dayLimit = effectiveLimit(limits.dayLimit, factor),
        groupHourLimit = effectiveLimit(limits.groupHourLimit, factor),
        groupDayLimit = effectiveLimit(limits.groupDayLimit, factor),
    )
}
