package io.astrbot.android.runtime

import android.content.Context
import io.astrbot.android.AppText
import io.astrbot.android.LocalizedStateException
import io.astrbot.android.R
import io.astrbot.android.checkLocalized
import io.astrbot.android.core.CancellableStartGate
import io.astrbot.android.core.SecretRedactor
import io.astrbot.android.userFacingMessage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

enum class NapCatStartStep { PREPARING, WAITING_DISPLAY, LAUNCHING, WAITING_LOGIN_WINDOW, WAITING_RENDER, COMMITTING }

internal fun napCatStartStepText(step: NapCatStartStep?): String = AppText.get(when (step) {
    NapCatStartStep.PREPARING -> R.string.napcat_start_step_preparing
    NapCatStartStep.WAITING_DISPLAY -> R.string.napcat_start_step_display
    NapCatStartStep.LAUNCHING -> R.string.napcat_start_step_launch
    NapCatStartStep.WAITING_LOGIN_WINDOW -> R.string.napcat_start_step_window
    NapCatStartStep.WAITING_RENDER -> R.string.napcat_start_step_render
    NapCatStartStep.COMMITTING -> R.string.napcat_start_step_committing
    null -> R.string.napcat_starting
})

data class NapCatState(
    val configuration: NapCatConfiguration = NapCatConfiguration(),
    val running: Boolean = false, val starting: Boolean = false, val desired: Boolean = false,
    val oneBotListening: Boolean = false, val astrBotListening: Boolean = false,
    val onlineUin: String? = null, val busy: Boolean = false, val error: String? = null,
    val astrBotPlatform: Boolean = false,
    val startStep: NapCatStartStep? = null,
    val startStartedAtMillis: Long = 0L,
    val lastStartDurationMs: Long = 0L,
)
object NapCatStore { val state = MutableStateFlow(NapCatState()) }

internal data class NapCatWindow(val id: String, val width: Int, val height: Int, val viewable: Boolean, val title: String)

internal interface NapCatProcessHandle {
    val isAlive: Boolean
    val inputStream: InputStream
    fun exitValue(): Int
    fun destroy()
    fun destroyForcibly()
    fun waitFor(timeoutMs: Long): Boolean
    fun closeStream()
}

internal interface NapCatEnvironment {
    val graceMs: Long get() = 3_000L
    val startTotalTimeoutMs: Long get() = 120_000L
    fun stepLabel(step: NapCatStartStep): String = step.name
    fun startTimeoutMessage(seconds: Long, step: NapCatStartStep): String = "QQ startup timed out after ${seconds}s at ${step.name}"
    fun windowTimeoutMessage(step: NapCatStartStep): String = "QQ window did not become ready at ${step.name}"
    fun prepareAssets()
    fun reconcileInjection()
    fun configuration(): NapCatConfiguration
    fun portAvailable(port: Int): Boolean
    suspend fun displayProbe(): Boolean
    fun desktopReady(): Boolean
    suspend fun windowCandidates(): List<NapCatWindow>
    suspend fun focusWindow(id: String): Boolean
    fun launch(session: String): NapCatProcessHandle
    suspend fun probe(queryLogin: Boolean): NapCatProbe
    suspend fun recover(session: String?, all: Boolean)
    fun desired(): Boolean
    fun hasAstrBotPlatform(): Boolean
    fun log(line: String)
    fun close()
}

private class ProcessNapCatProcess(private val process: Process) : NapCatProcessHandle {
    override val isAlive: Boolean get() = process.isAlive
    override val inputStream: InputStream get() = process.inputStream
    override fun exitValue(): Int = process.exitValue()
    override fun destroy() = process.destroy()
    override fun destroyForcibly() { process.destroyForcibly() }
    override fun waitFor(timeoutMs: Long): Boolean = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
    override fun closeStream() { runCatching { process.inputStream.close() } }
}

private class DefaultNapCatEnvironment(private val context: Context) : NapCatEnvironment {
    private val repository = NapCatRepository(context)
    private val desktop = DesktopRepository(context)
    private val runtime = BootstrapRuntime(context)

    override fun prepareAssets() = repository.prepareAssets()
    override fun reconcileInjection() = repository.reconcileInjection()
    override fun configuration(): NapCatConfiguration = repository.configuration()
    override fun portAvailable(port: Int): Boolean = runCatching {
        ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).use { true }
    }.getOrDefault(false)

    override suspend fun displayProbe(): Boolean = runCatching {
        runtime.execute("/usr/bin/env", "DISPLAY=:20", "XAUTHORITY=${DesktopRepository.GUEST}/Xauthority",
            "/usr/bin/xdpyinfo", "-display", ":20", timeoutSeconds = 5).exitCode == 0
    }.getOrDefault(false)

    override fun desktopReady(): Boolean = DesktopStore.state.value.webUiReady

    override suspend fun windowCandidates(): List<NapCatWindow> {
        val tree = runtime.execute("/usr/bin/env", "DISPLAY=:20", "XAUTHORITY=${DesktopRepository.GUEST}/Xauthority",
            "/usr/bin/xwininfo", "-root", "-tree", timeoutSeconds = 5)
        if (tree.exitCode != 0) return emptyList()
        val geometry = Regex("""(0x[0-9a-fA-F]+)\s+"([^"]*)"[^\n]*?\s(\d+)x(\d+)\+(-?\d+)\+(-?\d+)""")
        val result = mutableListOf<NapCatWindow>()
        for (line in tree.output.lineSequence()) {
            if (!line.contains("qq", ignoreCase = true)) continue
            val match = geometry.find(line) ?: continue
            val id = match.groupValues[1]
            val title = match.groupValues[2]
            val width = match.groupValues[3].toIntOrNull() ?: 0
            val height = match.groupValues[4].toIntOrNull() ?: 0
            if (width < 120 || height < 120) continue
            val info = runtime.execute("/usr/bin/env", "DISPLAY=:20", "XAUTHORITY=${DesktopRepository.GUEST}/Xauthority",
                "/usr/bin/xwininfo", "-id", id, timeoutSeconds = 5)
            val viewable = info.exitCode == 0 && info.output.contains("Map State: IsViewable")
            result.add(NapCatWindow(id, width, height, viewable, title))
        }
        return result.distinctBy { it.id }
    }

    override suspend fun focusWindow(id: String): Boolean {
        desktop.prepareAssets()
        val result = runCatching {
            runtime.execute("/usr/bin/env", "DISPLAY=:20", "XAUTHORITY=${DesktopRepository.GUEST}/Xauthority",
                "/usr/bin/python3", "${DesktopRepository.GUEST}/window_focus.py", id, timeoutSeconds = 8)
        }.getOrNull()
        val ok = result?.exitCode == 0
        repositoryLogger().append("[QQ] focus window $id: ${if (ok) "ok" else "failed"} ${result?.output?.trim()?.take(160).orEmpty()}")
        return ok
    }

    override fun launch(session: String): NapCatProcessHandle {
        val started = runtime.processBuilder("/usr/bin/env",
            "ASTRBOT_DESKTOP_OWNER=${DesktopRepository.GUEST}",
            "ASTRBOT_DESKTOP_ROLE=qq",
            "ASTRBOT_DESKTOP_SESSION=$session",
            "/bin/bash", "${NapCatRepository.GUEST}/napcat.sh").start()
        return ProcessNapCatProcess(started)
    }

    override suspend fun probe(queryLogin: Boolean): NapCatProbe = repository.probe(queryLogin)

    override suspend fun recover(session: String?, all: Boolean) {
        if (all) desktop.recoverProcesses("qq") else session?.let { desktop.recoverProcesses("qq", it) }
    }

    override fun desired(): Boolean = repository.desired()
    override fun hasAstrBotPlatform(): Boolean = repository.hasAstrBotPlatform()
    override fun log(line: String) { repositoryLogger().append(line) }
    override fun stepLabel(step: NapCatStartStep): String = napCatStartStepText(step)
    override fun startTimeoutMessage(seconds: Long, step: NapCatStartStep): String =
        AppText.get(R.string.napcat_start_timeout_step, seconds, stepLabel(step))
    override fun windowTimeoutMessage(step: NapCatStartStep): String =
        AppText.get(R.string.qq_window_timeout_step, stepLabel(step))
    override fun close() { repository.close() }

    private fun repositoryLogger() = RuntimeStore.log(context, LogCategory.NAPCAT)
}

/**
 * Owns the Linux QQ process that carries NapCat. Long awaits are cancellable through
 * [CancellableStartGate], so stop() can cancel a pending start without waiting for the
 * 90s display / 180s window timeouts. External process/window/focus/recover operations are
 * injected through [NapCatEnvironment] so the real start/stop paths are testable.
 */
class NapCatEngine internal constructor(
    private val scope: CoroutineScope,
    private val env: NapCatEnvironment,
    private val cleanupScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    constructor(context: Context, scope: CoroutineScope) : this(scope, DefaultNapCatEnvironment(context))

    private data class Owned(val process: NapCatProcessHandle, val session: String) {
        val cleanupStarted = AtomicBoolean(false)
        val cleanupDone = CompletableDeferred<Unit>()
    }

    private val control = Any()
    private val startGate = CancellableStartGate()
    private val activeOwned = AtomicReference<Owned?>(null)
    private var process: Owned? = null
    private var output: Job? = null
    private var monitor: Job? = null

    fun refresh() {
        NapCatStore.state.update {
            it.copy(configuration = env.configuration(), desired = env.desired(),
                astrBotPlatform = env.hasAstrBotPlatform())
        }
    }

    suspend fun start() {
        synchronized(control) { if (process?.process?.isAlive == true) return }
        startGate.run { session -> startManaged(session) }
    }

    private suspend fun startManaged(session: CancellableStartGate.Session) {
        var committed = false
        var owned: Owned? = null
        val startedAtWall = System.currentTimeMillis()
        val startedAtNanos = System.nanoTime()
        val totalTimeoutMs = env.startTotalTimeoutMs.coerceAtLeast(1L)
        val deadlineNanos = startedAtNanos + totalTimeoutMs * 1_000_000L
        var currentStep = NapCatStartStep.PREPARING
        try {
            ensureStartActive(session, deadlineNanos, currentStep, startedAtNanos)
            env.prepareAssets()
            ensureStartActive(session, deadlineNanos, currentStep, startedAtNanos)
            stopLocked(cleanAll = false)
            ensureStartActive(session, deadlineNanos, currentStep, startedAtNanos)
            beginStartStep(session, deadlineNanos, currentStep, startedAtWall, startedAtNanos)
            // QQ install/update or a plain-QQ launch restores resources/app; re-apply the loader.
            env.reconcileInjection()
            ensureStartActive(session, deadlineNanos, currentStep, startedAtNanos)
            val configuration = env.configuration()
            ensureStartActive(session, deadlineNanos, currentStep, startedAtNanos)
            checkLocalized(configuration.programInstalled) { AppText.get(R.string.napcat_install_first) }
            checkLocalized(configuration.qqInstalled) { AppText.get(R.string.desktop_qq_install_first) }
            checkLocalized(configuration.injected) { AppText.get(R.string.napcat_inject_required) }
            // Leftovers from an earlier App process would own the port; never kill an unknown process.
            for (port in listOf(NapCatRepository.ONEBOT_PORT, NapCatRepository.WEBUI_PORT)) {
                ensureStartActive(session, deadlineNanos, currentStep, startedAtNanos)
                checkLocalized(env.portAvailable(port)) { AppText.get(R.string.napcat_port_in_use, port) }
                ensureStartActive(session, deadlineNanos, currentStep, startedAtNanos)
            }
            currentStep = NapCatStartStep.WAITING_DISPLAY
            beginStartStep(session, deadlineNanos, currentStep, startedAtWall, startedAtNanos)
            awaitDisplay(session, deadlineNanos, startedAtNanos)
            currentStep = NapCatStartStep.LAUNCHING
            beginStartStep(session, deadlineNanos, currentStep, startedAtWall, startedAtNanos)
            val launched = launch()
            owned = launched
            activeOwned.set(launched)
            ensureStartActive(session, deadlineNanos, currentStep, startedAtNanos)
            currentStep = NapCatStartStep.WAITING_LOGIN_WINDOW
            beginStartStep(session, deadlineNanos, currentStep, startedAtWall, startedAtNanos)
            // A live launcher alone does not mean the login/QR window is mapped.
            val window = awaitLoginWindow(session, launched, deadlineNanos, startedAtNanos)
            env.log("[QQ] login window mapped: ${window.id} ${window.width}x${window.height} \"${window.title}\"")
            currentStep = NapCatStartStep.WAITING_RENDER
            beginStartStep(session, deadlineNanos, currentStep, startedAtWall, startedAtNanos)
            delayGrace(session, launched, deadlineNanos, startedAtNanos)
            currentStep = NapCatStartStep.COMMITTING
            beginStartStep(session, deadlineNanos, currentStep, startedAtWall, startedAtNanos)
            val stillActive = currentCoroutineContext().isActive
            val committedHere = synchronized(control) {
                if (session.isCancelled() || !stillActive) false else {
                    process = launched
                    committed = true
                    val elapsed = (System.currentTimeMillis() - startedAtWall).coerceAtLeast(0L)
                    NapCatStore.state.update { it.copy(running = true, starting = false, error = null,
                        oneBotListening = false, startStep = null, startStartedAtMillis = 0L, lastStartDurationMs = elapsed) }
                    true
                }
            }
            if (!committedHere) throw CancellationException("Start cancelled")
            activeOwned.set(null)
            val outputJob = scope.launch(Dispatchers.IO) {
                runCatching { launched.process.inputStream.bufferedReader().useLines { lines -> lines.forEach { line ->
                    env.log("[QQ] ${SecretRedactor.redact(line)}")
                } } }
            }
            synchronized(control) { if (process === launched) output = outputJob else outputJob.cancel() }
            val monitorJob = scope.launch(Dispatchers.IO) { monitorLoop(launched) }
            synchronized(control) { if (process === launched) monitor = monitorJob else monitorJob.cancel() }
            refresh()
        } catch (failure: Throwable) {
            if (!committed) {
                val pending = activeOwned.get() ?: owned
                val error = when (failure) {
                    // A watchdog timeout may already have written the timeout reason/step; preserve it.
                    is CancellationException -> NapCatStore.state.value.error
                    else -> failure.userFacingMessage() ?: env.startTimeoutMessage((totalTimeoutMs / 1000).coerceAtLeast(1), currentStep)
                }
                cleanupFailedStart(pending, error, startedAtWall)
            }
            throw failure
        } finally {
            if (!committed) {
                synchronized(control) {
                    if (process == null) NapCatStore.state.update {
                        if (it.starting && it.startStep != null) it.copy(starting = false, startStep = null, startStartedAtMillis = 0L) else it
                    }
                }
            }
        }
    }

    private suspend fun ensureStartActive(
        session: CancellableStartGate.Session,
        deadlineNanos: Long,
        step: NapCatStartStep,
        startedAtNanos: Long,
    ) {
        session.ensureActive()
        currentCoroutineContext().ensureActive()
        if (remainingMs(deadlineNanos) <= 0L) throw startTimeout(step, startedAtNanos)
    }

    private suspend fun beginStartStep(
        session: CancellableStartGate.Session,
        deadlineNanos: Long,
        step: NapCatStartStep,
        startedAtWall: Long,
        startedAtNanos: Long,
    ) {
        ensureStartActive(session, deadlineNanos, step, startedAtNanos)
        updateStartStep(step, startedAtWall)
        if (session.isCancelled() || !currentCoroutineContext().isActive) {
            NapCatStore.state.update {
                if (it.starting && it.startStep == step) it.copy(starting = false, startStep = null, startStartedAtMillis = 0L) else it
            }
            session.ensureActive()
            currentCoroutineContext().ensureActive()
        }
    }

    private fun updateStartStep(step: NapCatStartStep, startedAtWall: Long) {
        NapCatStore.state.update { it.copy(starting = true, error = null, startStep = step,
            startStartedAtMillis = if (it.startStartedAtMillis > 0L) it.startStartedAtMillis else startedAtWall) }
    }

    private fun remainingMs(deadlineNanos: Long): Long = ((deadlineNanos - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)

    private fun startTimeout(step: NapCatStartStep, startedAtNanos: Long): LocalizedStateException {
        val elapsedMs = ((System.nanoTime() - startedAtNanos) / 1_000_000L).coerceAtLeast(0L)
        val seconds = (elapsedMs / 1000L).coerceAtLeast(1L)
        env.log("[QQ] start timeout step=${env.stepLabel(step)} after ${elapsedMs}ms")
        return LocalizedStateException(env.startTimeoutMessage(seconds, step))
    }

    private suspend fun awaitDisplay(session: CancellableStartGate.Session, deadlineNanos: Long, startedAtNanos: Long) {
        val budget = minOf(DISPLAY_WAIT_MS, remainingMs(deadlineNanos))
        if (budget <= 0L) throw startTimeout(NapCatStartStep.WAITING_DISPLAY, startedAtNanos)
        val ready = withTimeoutOrNull(budget) {
            while (true) {
                ensureStartActive(session, deadlineNanos, NapCatStartStep.WAITING_DISPLAY, startedAtNanos)
                if (env.displayProbe() && env.desktopReady()) return@withTimeoutOrNull true
                ensureStartActive(session, deadlineNanos, NapCatStartStep.WAITING_DISPLAY, startedAtNanos)
                delay(400)
            }
            @Suppress("UNREACHABLE_CODE") false
        }
        session.ensureActive()
        currentCoroutineContext().ensureActive()
        if (ready != true) throw startTimeout(NapCatStartStep.WAITING_DISPLAY, startedAtNanos)
    }

    private suspend fun awaitLoginWindow(
        session: CancellableStartGate.Session,
        owned: Owned,
        deadlineNanos: Long,
        startedAtNanos: Long,
    ): NapCatWindow {
        var focusedOnce = false
        var lastFocusSuccessAt = 0L
        var lastFocusAttemptAt = 0L
        val budget = minOf(WINDOW_WAIT_MS, remainingMs(deadlineNanos))
        if (budget <= 0L) throw startTimeout(NapCatStartStep.WAITING_LOGIN_WINDOW, startedAtNanos)
        val window = withTimeoutOrNull(budget) {
            while (owned.process.isAlive) {
                ensureStartActive(session, deadlineNanos, NapCatStartStep.WAITING_LOGIN_WINDOW, startedAtNanos)
                val windows = env.windowCandidates()
                ensureStartActive(session, deadlineNanos, NapCatStartStep.WAITING_LOGIN_WINDOW, startedAtNanos)
                val visible = windows.firstOrNull { it.viewable }
                if (visible != null) return@withTimeoutOrNull visible
                val candidate = windows.maxByOrNull { it.width * it.height }
                if (candidate != null) {
                    val now = System.nanoTime() / 1_000_000
                    val shouldTry = (!focusedOnce || now - lastFocusSuccessAt >= 5_000) &&
                        (lastFocusAttemptAt == 0L || now - lastFocusAttemptAt >= 1_500)
                    if (shouldTry) {
                        lastFocusAttemptAt = now
                        ensureStartActive(session, deadlineNanos, NapCatStartStep.WAITING_LOGIN_WINDOW, startedAtNanos)
                        if (env.focusWindow(candidate.id)) {
                            focusedOnce = true
                            lastFocusSuccessAt = now
                        }
                        ensureStartActive(session, deadlineNanos, NapCatStartStep.WAITING_LOGIN_WINDOW, startedAtNanos)
                    }
                }
                delay(1_000)
            }
            null
        }
        session.ensureActive()
        currentCoroutineContext().ensureActive()
        if (window == null) {
            if (!owned.process.isAlive) throw LocalizedStateException(env.windowTimeoutMessage(NapCatStartStep.WAITING_LOGIN_WINDOW))
            throw startTimeout(NapCatStartStep.WAITING_LOGIN_WINDOW, startedAtNanos)
        }
        return window
    }

    private suspend fun delayGrace(session: CancellableStartGate.Session, owned: Owned, deadlineNanos: Long, startedAtNanos: Long) {
        val budget = remainingMs(deadlineNanos)
        if (env.graceMs > 0L) {
            if (budget <= 0L) throw startTimeout(NapCatStartStep.WAITING_RENDER, startedAtNanos)
            if (env.graceMs > budget) {
                delay(budget)
                ensureStartActive(session, deadlineNanos, NapCatStartStep.WAITING_RENDER, startedAtNanos)
                throw startTimeout(NapCatStartStep.WAITING_RENDER, startedAtNanos)
            }
            delay(env.graceMs)
            ensureStartActive(session, deadlineNanos, NapCatStartStep.WAITING_RENDER, startedAtNanos)
        } else {
            ensureStartActive(session, deadlineNanos, NapCatStartStep.WAITING_RENDER, startedAtNanos)
        }
        if (!owned.process.isAlive) {
            throw LocalizedStateException(env.windowTimeoutMessage(NapCatStartStep.WAITING_RENDER))
        }
    }

    private suspend fun monitorLoop(owned: Owned) {
        var tick = 0
        while (currentCoroutineContext().isActive) {
            val alive = synchronized(control) { process === owned && owned.process.isAlive }
            if (!alive) break
            val probe = runCatching { env.probe(queryLogin = tick % 3 == 0) }.getOrNull()
            if (probe != null) {
                synchronized(control) {
                    if (process === owned) NapCatStore.state.update {
                        it.copy(oneBotListening = probe.oneBotListening, astrBotListening = probe.astrBotListening,
                            onlineUin = probe.onlineUin ?: it.onlineUin)
                    }
                }
            }
            tick++
            delay(2000)
        }
        var previousOutput: Job? = null
        val cleanup = synchronized(control) {
            if (process === owned) {
                process = null; monitor = null
                previousOutput = output; output = null
                true
            } else false
        }
        if (!cleanup) return
        val code = runCatching { owned.process.exitValue() }.getOrDefault(-1)
        env.log("[QQ] launcher exited: $code")
        runCatching { previousOutput?.cancelAndJoin() }
        recoverBounded(owned.session, all = false, budgetMs = RECOVER_BUDGET_MS)
        synchronized(control) {
            if (process == null) NapCatStore.state.update { state -> state.copy(running = false, oneBotListening = false,
                starting = false, startStep = null, startStartedAtMillis = 0L, error = AppText.get(R.string.napcat_exited, code)) }
        }
    }

    /** User-triggered retry from the QR page: raise/map/focus the QQ login window if present. */
    suspend fun focusLoginWindow(): Boolean = withContext(Dispatchers.IO) {
        val windows = env.windowCandidates()
        val candidate = windows.firstOrNull { it.viewable } ?: windows.maxByOrNull { it.width * it.height } ?: return@withContext false
        env.focusWindow(candidate.id)
    }

    /**
     * One-time cleanup ownership: whichever of start-catch/stop claims the atomic flag terminates
     * and recovers the process; the other waits for cleanupDone (bounded) and never duplicates it.
     */
    private suspend fun cleanupFailedStart(owned: Owned?, error: String?, startedAtWall: Long = 0L, waitMs: Long = CLEANUP_WAIT_MS) {
        if (owned != null) {
            if (owned.cleanupStarted.compareAndSet(false, true)) {
                withContext(NonCancellable + Dispatchers.IO) {
                    try {
                        cleanupOwned(owned)
                    } finally {
                        owned.cleanupDone.complete(Unit)
                        activeOwned.compareAndSet(owned, null)
                    }
                }
            } else {
                val finished = withTimeoutOrNull(waitMs) { owned.cleanupDone.await(); true } ?: false
                if (!finished) env.log("[QQ] cleanup wait timed out after ${waitMs}ms; converged to STOPPED")
            }
        }
        val duration = if (startedAtWall > 0L) (System.currentTimeMillis() - startedAtWall).coerceAtLeast(0L) else null
        NapCatStore.state.update {
            // Never clear a timeout/error written by the watchdog while cleanup is converging.
            val finalError = error ?: it.error
            it.copy(starting = false, running = false, oneBotListening = false, error = finalError,
                startStep = null, startStartedAtMillis = 0L,
                lastStartDurationMs = duration ?: it.lastStartDurationMs)
        }
    }

    private suspend fun cleanupOwned(owned: Owned) {
        terminate(owned.process)
        recoverBounded(owned.session, all = false, budgetMs = RECOVER_BUDGET_MS)
    }

    private fun launch(): Owned {
        val session = UUID.randomUUID().toString().replace("-", "")
        return Owned(env.launch(session), session)
    }

    suspend fun stop(): Unit = withContext(NonCancellable + Dispatchers.IO) {
        val begin = System.nanoTime()
        fun elapsedMs() = (System.nanoTime() - begin) / 1_000_000
        val cancelled = startGate.cancel(timeoutMs = GATE_CANCEL_WAIT_MS)
        if (!cancelled) env.log("[QQ] start gate cancel timed out after ${GATE_CANCEL_WAIT_MS}ms")
        val pending = activeOwned.getAndSet(null)
        if (pending != null) {
            val waitBudget = (STOP_TOTAL_BUDGET_MS - elapsedMs()).coerceAtLeast(0)
            cleanupFailedStart(pending, null, waitMs = waitBudget)
        }
        val remaining = (STOP_TOTAL_BUDGET_MS - elapsedMs()).coerceAtLeast(0)
        stopLocked(cleanAll = false, recoverBudgetMs = minOf(RECOVER_BUDGET_MS, remaining))
        val total = elapsedMs()
        if (total > STOP_TOTAL_BUDGET_MS) env.log("[QQ] stop exceeded ${STOP_TOTAL_BUDGET_MS}ms budget: ${total}ms")
    }

    /** Recover QQ leftovers from an earlier App process that no record points at any more. */
    suspend fun cleanup() = withContext(NonCancellable + Dispatchers.IO) {
        startGate.cancel(timeoutMs = GATE_CANCEL_WAIT_MS)
        val pending = activeOwned.getAndSet(null)
        if (pending != null) cleanupFailedStart(pending, null)
        stopLocked(cleanAll = true, recoverBudgetMs = RECOVER_BUDGET_MS)
        refresh()
    }

    private fun terminate(owned: NapCatProcessHandle?) {
        if (owned == null) return
        owned.destroy()
        if (!owned.waitFor(TERMINATE_GRACE_MS)) {
            owned.destroyForcibly()
            owned.waitFor(KILL_GRACE_MS)
        }
        runCatching { owned.closeStream() }
    }

    private suspend fun recoverBounded(session: String?, all: Boolean, budgetMs: Long) {
        if (budgetMs <= 0L) {
            env.log("[QQ] recover skipped: cleanup budget exhausted")
            return
        }
        val job = cleanupScope.launch(Dispatchers.IO) {
            runCatching { env.recover(session, all) }.onFailure { env.log("[QQ] recover failed: ${it.message ?: it.javaClass.simpleName}") }
        }
        val completed = withTimeoutOrNull(budgetMs) { job.join(); true } ?: false
        if (!completed) {
            job.cancel()
            env.log("[QQ] recover timed out after ${budgetMs}ms; converged to STOPPED")
        }
    }

    private suspend fun stopLocked(cleanAll: Boolean, recoverBudgetMs: Long = RECOVER_BUDGET_MS) {
        val owned: Owned?
        val previousMonitor: Job?
        val previousOutput: Job?
        synchronized(control) {
            owned = process; process = null
            previousMonitor = monitor; monitor = null
            previousOutput = output; output = null
        }
        try {
            previousMonitor?.cancelAndJoin()
            terminate(owned?.process)
            previousOutput?.cancel()
            val budget = if (cleanAll) RECOVER_BUDGET_MS else minOf(RECOVER_BUDGET_MS, recoverBudgetMs)
            if (owned != null || cleanAll) recoverBounded(owned?.session, all = cleanAll, budgetMs = budget)
        } finally {
            synchronized(control) {
                if (process == null) NapCatStore.state.update { it.copy(running = false, starting = false, oneBotListening = false,
                    startStep = null, startStartedAtMillis = 0L) }
            }
        }
    }

    suspend fun close() {
        runCatching { stop() }
        env.close()
        cleanupScope.cancel()
    }

    companion object {
        private const val DEFAULT_START_TIMEOUT_MS = 120_000L
        private const val DISPLAY_WAIT_MS = 45_000L
        private const val WINDOW_WAIT_MS = 90_000L
        private const val GATE_CANCEL_WAIT_MS = 500L
        private const val TERMINATE_GRACE_MS = 1_000L
        private const val KILL_GRACE_MS = 1_000L
        private const val RECOVER_BUDGET_MS = 2_000L
        private const val CLEANUP_BUDGET_MS = 4_000L
        private const val CLEANUP_WAIT_MS = 4_500L
        private const val STOP_TOTAL_BUDGET_MS = 5_000L
    }
}
