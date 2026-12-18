package io.astrbot.android.runtime

import android.content.Context
import io.astrbot.android.core.InstallationRefreshGate
import kotlinx.coroutines.sync.withLock

/**
 * Lifecycle/Compose entry-point wrapper: refresh failures are logged to the manager log and
 * never escape into lifecycleScope (which would crash the app). Cancellation is rethrown.
 */
internal suspend fun refreshInstallationSafely(context: Context, source: String = "lifecycle") {
    var failure: Throwable? = null
    InstallationRefreshGate.run(
        refresh = {
            RuntimeStore.operationLock.withLock { RuntimeStore.refreshInstallation(context) }
        },
        onFailure = { failure = it },
    )
    failure?.let { error ->
        runCatching {
            RuntimeStore.log(context, LogCategory.MANAGER).append(
                "${java.time.Instant.now()} [manager] refreshInstallation failed ($source): " +
                    "${error.javaClass.name}: ${error.message ?: ""}\n${error.stackTraceToString().take(4000)}",
            )
        }
    }
}
