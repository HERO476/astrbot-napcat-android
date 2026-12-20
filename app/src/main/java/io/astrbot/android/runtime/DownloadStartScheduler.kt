package io.astrbot.android.runtime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Version/attempt-scoped single-flight download start:
 * - gates are keyed by version + attempt generation, so an old probe that is still finishing
 *   after cancel/new-version never blocks the new version;
 * - after a probe finishes and releases its gate, if the state is still DOWNLOADING without a
 *   DownloadManager id (e.g. the start was skipped while the gate was held), reschedule once.
 */
internal class DownloadStartScheduler(
    private val scope: CoroutineScope,
    private val keyOf: (PendingApkUpdate) -> String = { pending ->
        "${pending.version}#${pending.attemptId.ifBlank { pending.url }}"
    },
) {
    internal data class Hooks(
        val readRecord: () -> PendingApkUpdate?,
        val currentState: () -> ApkUpdateState,
        val isReadyValid: (PendingApkUpdate) -> Boolean,
        val publishReady: (PendingApkUpdate) -> Unit,
        val resolveSource: suspend (PendingApkUpdate) -> PendingApkUpdate,
        val enqueue: (PendingApkUpdate) -> Unit,
    )

    private val lock = Any()
    private val gates = ConcurrentHashMap<String, AtomicBoolean>()

    fun start(pending: PendingApkUpdate, hooks: Hooks) = startInternal(pending, hooks, allowReschedule = true)

    private fun startInternal(pending: PendingApkUpdate, hooks: Hooks, allowReschedule: Boolean) {
        synchronized(lock) {
            val current = hooks.readRecord()
            if (current != null && sameAttempt(current, pending)) {
                if (current.ready) {
                    if (hooks.isReadyValid(current)) hooks.publishReady(current)
                    return
                }
                if (current.downloadId > 0L) return
            }
        }
        val key = keyOf(pending)
        val gate = synchronized(lock) {
            val existing = gates[key]
            if (existing != null) {
                if (!existing.compareAndSet(false, true)) return
                existing
            } else {
                AtomicBoolean(true).also { gates[key] = it }
            }
        }
        scope.launch {
            try {
                val selected = hooks.resolveSource(pending)
                synchronized(lock) {
                    val current = hooks.readRecord()
                    if (current == null || !sameAttempt(current, pending)) return@launch
                    if (hooks.currentState().phase == ApkUpdatePhase.FAILED) return@launch
                    if (current.ready) {
                        if (hooks.isReadyValid(current)) hooks.publishReady(current)
                        return@launch
                    }
                    if (current.downloadId > 0L) return@launch
                    hooks.enqueue(selected)
                }
            } finally {
                synchronized(lock) {
                    gate.set(false)
                    if (gates[key] === gate) gates.remove(key)
                }
                if (allowReschedule) rescheduleIfStuck(hooks)
            }
        }
    }

    private fun rescheduleIfStuck(hooks: Hooks) {
        val state = hooks.currentState()
        if (state.phase != ApkUpdatePhase.DOWNLOADING || state.downloadId > 0L) return
        val record = hooks.readRecord() ?: return
        if (record.version != state.version) return
        startInternal(record, hooks, allowReschedule = true)
    }

    private fun sameAttempt(current: PendingApkUpdate, pending: PendingApkUpdate): Boolean =
        current.version == pending.version && current.url == pending.url &&
            (pending.attemptId.isBlank() || current.attemptId == pending.attemptId)
}
