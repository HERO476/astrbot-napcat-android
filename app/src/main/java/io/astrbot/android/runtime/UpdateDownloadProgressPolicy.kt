package io.astrbot.android.runtime

internal data class DownloadTransferStatus(
    val waiting: Boolean,
    val paused: Boolean,
    val text: String,
)

internal enum class DownloadStallAction { RETRY_DIRECT, SWITCH_SOURCE, FAIL }

/**
 * Pure policy for DownloadManager transfer status, speed smoothing and stall recovery.
 *
 * Status/reason numbers mirror android.app.DownloadManager constants so they can be exercised
 * directly in JVM behavior tests without Android framework stubs.
 */
internal object UpdateDownloadProgressPolicy {
    // DownloadManager.STATUS_* values.
    const val STATUS_PENDING = 1
    const val STATUS_RUNNING = 2
    const val STATUS_PAUSED = 4

    // DownloadManager.PAUSED_* reasons.
    const val PAUSED_WAITING_TO_RETRY = 1
    const val PAUSED_WAITING_FOR_NETWORK = 2
    const val PAUSED_QUEUED_FOR_WIFI = 3
    const val PAUSED_UNKNOWN = 4

    /** Consecutive no-byte-growth time before a stalled source is retried or failed. */
    const val STALL_TIMEOUT_MILLIS = 18_000L

    /** Keep the last positive speed briefly so slow byte updates do not flicker to 0 every poll. */
    const val SPEED_STALE_GRACE_MILLIS = 2_000L

    fun statusOf(status: Int, reason: Int): DownloadTransferStatus? = when (status) {
        STATUS_PENDING -> DownloadTransferStatus(
            waiting = true,
            paused = false,
            text = "等待网络连接，正在排队下载…",
        )
        STATUS_PAUSED -> DownloadTransferStatus(
            waiting = true,
            paused = true,
            text = when (reason) {
                PAUSED_QUEUED_FOR_WIFI -> "已暂停，等待 Wi-Fi 继续下载…"
                PAUSED_WAITING_TO_RETRY -> "已暂停，等待网络恢复后重试…"
                PAUSED_WAITING_FOR_NETWORK -> "已暂停，等待网络恢复…"
                else -> "已暂停，等待网络恢复…"
            },
        )
        else -> null
    }

    fun nextSpeed(
        previousSpeed: Long,
        previousBytes: Long,
        currentBytes: Long,
        elapsedMillis: Long,
        millisSinceGrowth: Long,
    ): Long {
        if (elapsedMillis <= 0L) return previousSpeed.coerceAtLeast(0L)
        if (currentBytes < previousBytes) return 0L
        val delta = currentBytes - previousBytes
        if (delta > 0L) return (delta * 1000L / elapsedMillis).coerceAtLeast(0L)
        return if (millisSinceGrowth >= SPEED_STALE_GRACE_MILLIS) 0L else previousSpeed.coerceAtLeast(0L)
    }

    /**
     * - multi-source records: a stalled running source (or stuck mirror) switches to the next source;
     * - legacy mirror record (no next source): keeps the one-time direct retry action;
     * - legacy direct/running source with no next source: retryable failure;
     * - direct pending/paused (waiting for network) stays waiting instead of failing on a timer.
     */
    fun stallAction(
        status: Int,
        noGrowthMillis: Long,
        isMirror: Boolean,
        mirrorRetryDone: Boolean,
        hasNextSource: Boolean = false,
    ): DownloadStallAction? {
        if (noGrowthMillis < STALL_TIMEOUT_MILLIS) return null
        if (hasNextSource) {
            if (status == STATUS_RUNNING) return DownloadStallAction.SWITCH_SOURCE
            if (isMirror) return DownloadStallAction.SWITCH_SOURCE
            return null
        }
        if (isMirror && !mirrorRetryDone) return DownloadStallAction.RETRY_DIRECT
        if (status == STATUS_RUNNING) return DownloadStallAction.FAIL
        return null
    }
}
