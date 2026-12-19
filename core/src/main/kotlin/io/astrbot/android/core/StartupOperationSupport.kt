package io.astrbot.android.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Arms a hard timeout for one startup operation. The timeout reason is stored before the
 * operation job is cancelled so callers can treat the cancellation as a timeout and roll back.
 */
class StartupTimeoutWatchdog(private val scope: CoroutineScope) {
    private val timedOut = AtomicBoolean(false)
    private val reason = AtomicReference<String?>(null)
    private var job: Job? = null

    val isTimedOut: Boolean get() = timedOut.get()
    val timeoutReason: String? get() = reason.get()

    fun arm(timeoutMs: Long?, executingJob: Job?, onTimeout: () -> String) {
        timedOut.set(false)
        reason.set(null)
        job?.cancel()
        job = null
        if (timeoutMs == null || timeoutMs <= 0L) return
        job = scope.launch {
            delay(timeoutMs)
            val message = onTimeout()
            reason.set(message)
            timedOut.set(true)
            executingJob?.cancel(CancellationException(message))
        }
    }

    fun disarm() {
        job?.cancel()
        job = null
    }
}

/**
 * Rolls back services whose desiredRunning survived a failed/timed-out startup operation.
 * The rollback itself must complete even though the caller's coroutine may already be cancelled.
 */
class StartupServiceRecovery(
    private val supervisors: Map<ServiceId, ProcessSupervisor>,
    private val clearDesired: (ServiceId) -> Unit,
    private val log: (String) -> Unit,
) {
    suspend fun rollbackForFailure(action: String, id: ServiceId?, failure: Throwable?, watchdogTimedOut: Boolean) {
        if (action !in ROLLBACK_ACTIONS) return
        if (!watchdogTimedOut && failure == null) return
        rollbackUnreadyServices(action, id)
    }

    suspend fun rollbackUnreadyServices(action: String, id: ServiceId?) {
        val candidates = if (action == "start" || action == "restart") listOf(id ?: ServiceId.ASTRBOT) else listOf(ServiceId.ASTRBOT)
        withContext(NonCancellable) {
            for (serviceId in candidates) {
                val status = supervisors.getValue(serviceId).state.value
                if (status.desiredRunning && status.health != HealthState.AVAILABLE) {
                    runCatching { clearDesired(serviceId) }
                    runCatching { supervisors.getValue(serviceId).stop() }
                    log("[startup] rolled back unready ${serviceId.label}")
                }
            }
        }
    }

    companion object {
        val ROLLBACK_ACTIONS = setOf("start", "restart", "reconcile", "initialize")
    }
}
