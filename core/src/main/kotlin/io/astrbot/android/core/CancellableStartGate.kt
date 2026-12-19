package io.astrbot.android.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Serializes one start operation while allowing stop() to cancel it during long awaits.
 * The gate itself holds no lock across waits; the start body is a cancellable coroutine child.
 */
class CancellableStartGate {
    class Session internal constructor() {
        internal val cancelled = AtomicBoolean(false)
        @Volatile internal var job: Job? = null

        fun isCancelled(): Boolean = cancelled.get()

        fun ensureActive() {
            if (cancelled.get()) throw CancellationException("Start cancelled")
        }
    }

    private val lock = Any()
    private var active: Session? = null

    /** Runs [work] as the single active start; throws CancellationException when cancelled by [cancel]. */
    suspend fun run(work: suspend (Session) -> Unit): Boolean {
        val session = Session()
        synchronized(lock) {
            if (active != null) return false
            active = session
        }
        try {
            coroutineScope {
                val job = launch(start = CoroutineStart.LAZY) { work(session) }
                session.job = job
                job.start()
                job.join()
            }
        } finally {
            synchronized(lock) { if (active === session) active = null }
        }
        if (session.cancelled.get()) throw CancellationException("Start cancelled")
        return true
    }

    /** Cancels an in-flight start and waits up to [timeoutMs] for its cancellation cleanup. */
    suspend fun cancel(timeoutMs: Long = 1500L): Boolean {
        val session = synchronized(lock) { active } ?: return true
        session.cancelled.set(true)
        val job = session.job
        job?.cancel()
        return withTimeoutOrNull(timeoutMs) { job?.join(); true } ?: false
    }
}
