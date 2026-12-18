package io.astrbot.android.core

import kotlinx.coroutines.CancellationException

/**
 * Lifecycle-boundary guard for installation refresh:
 * - normal failures are contained and reported via [onFailure] (which itself cannot escape);
 * - coroutine cancellation is rethrown so structured concurrency still works.
 */
object InstallationRefreshGate {
    suspend fun run(refresh: suspend () -> Unit, onFailure: (Throwable) -> Unit): Boolean {
        return try {
            refresh()
            true
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            runCatching { onFailure(failure) }
            false
        }
    }
}
