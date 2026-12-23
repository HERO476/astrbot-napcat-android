package io.astrbot.android.core

/** 24-hour throttle for automatic update checks; manual checks bypass this helper. */
object UpdateCheckSchedule {
    const val INTERVAL_MILLIS: Long = 24L * 60L * 60L * 1000L

    fun isDue(lastAttemptAtMillis: Long, nowMillis: Long, enabled: Boolean = true): Boolean {
        if (!enabled) return false
        if (lastAttemptAtMillis <= 0L) return true
        if (nowMillis < lastAttemptAtMillis) return true
        return nowMillis - lastAttemptAtMillis >= INTERVAL_MILLIS
    }

    /**
     * A persisted "update available" result with a missing/malformed SHA-256 must not be reused
     * under the 24h throttle; force a fresh check so newly available API digest / .sha256 applies.
     */
    fun needsShaRefresh(hasUpdate: Boolean, expectedSha256: String?): Boolean =
        hasUpdate && !UpdateMultiSourcePolicy.isValidExpectedSha256(expectedSha256.orEmpty())
}
