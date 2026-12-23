package io.astrbot.android.runtime

/** Pure start/restart decision helpers for [DeltaUpdateService] (keeps recovery testable). */
internal object DeltaUpdateServiceRecovery {
    const val ACTION_START = "io.astrbot.android.action.DELTA_START"
    const val ACTION_CANCEL = "io.astrbot.android.action.DELTA_CANCEL"
    const val ACTION_INSTALL = "io.astrbot.android.action.DELTA_INSTALL"

    /** Only a null intent from START_STICKY is a system restart; explicit ACTION_START is normal. */
    fun isStickyRestart(intentMissing: Boolean): Boolean = intentMissing

    /** Sticky restart triggers resume at most once; normal starts never trigger resume. */
    fun shouldResume(intentMissing: Boolean, alreadyResumed: Boolean): Boolean =
        isStickyRestart(intentMissing) && !alreadyResumed

    /** PREPARING is an in-flight request before the record is persisted and must not reset to IDLE. */
    fun keepsPreparing(phaseName: String?): Boolean = phaseName == "PREPARING"
}
