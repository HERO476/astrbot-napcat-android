package io.astrbot.android.core

import kotlinx.coroutines.CancellationException

/**
 * Runs one update check while guaranteeing `onChecking(false)` on success, failure, timeout and
 * cancellation. `commit` (which records the attempt/result) is skipped when the check is cancelled
 * or fails before returning, so a cancelled request cannot consume the 24h automatic-check slot.
 */
object UpdateCheckRunner {
    suspend fun <T> run(
        onChecking: (Boolean) -> Unit,
        perform: suspend () -> T,
        commit: (T) -> Unit,
    ): T {
        onChecking(true)
        try {
            val result = perform()
            commit(result)
            return result
        } finally {
            onChecking(false)
        }
    }

    /** Explicit helper documenting that cancellation must never be converted into a result. */
    fun isCancellation(failure: Throwable): Boolean = failure is CancellationException
}
