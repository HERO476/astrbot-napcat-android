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

data class NapCatState(
    val configuration: NapCatConfiguration = NapCatConfiguration(),
    val running: Boolean = false, val starting: Boolean = false, val desired: Boolean = false,
    val oneBotListening: Boolean = false, val astrBotListening: Boolean = false,
    val onlineUin: String? = null, val busy: Boolean = false, val error: String? = null,
    val astrBotPlatform: Boolean = false,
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
        try {
            session.ensureActive()
            env.prepareAssets()
            stopLocked(cleanAll = false)
            // QQ install/update or a plain-QQ launch restores resources/app; re-apply the loader.
            env.reconcileInjection()
            val configuration = env.configuration()
            checkLocalized(configuration.programInstalled) { AppText.get(R.string.napcat_install_first) }
            checkLocalized(configuration.qqInstalled) { AppText.get(R.string.desktop_qq_install_first) }
            checkLocalized(configuration.injected) { AppText.get(R.string.napcat_inject_required) }
            // Leftovers from an earlier App process would own the port; never kill an unknown process.
            for (port in listOf(NapCatRepository.ONEBOT_PORT, NapCatRepository.WEBUI_PORT)) checkLocalized(env.portAvailable(port)) {
                AppText.get(R.string.napcat_port_in_use, port)
            }
            session.ensureActive()
            NapCatStore.state.update { it.copy(starting = true, error = null) }
            awaitDisplay(session)
            session.ensureActive()
            val launched = launch()
            owned = launched
            activeOwned.set(launched)
            session.ensureActive()
            // A live launcher alone does not mean the login/QR window is mapped.
            val window = awaitLoginWindow(session, launched)
            env.log("[QQ] login window mapped: ${window.id} ${window.width}x${window.height} \"${window.title}\"")
            delayGrace(session, launched)
            session.ensureActive()
            val committedHere = synchronized(control) {
                if (session.isCancelled()) false else {
                    process = launched
                    committed = true
                    NapCatStore.state.update { it.copy(running = true, starting = false, error = null, oneBotListening = false) }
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
                    is CancellationException -> null
                    else -> failure.userFacingMessage() ?: AppText.get(R.string.qq_window_timeout)
                }
                cleanupFailedStart(pending, error)
            }
            throw failure
        }
    }

    private suspend fun awaitDisplay(session: CancellableStartGate.Session) {
        val ready = withTimeoutOrNull(DISPLAY_WAIT_MS) {
            while (true) {
                session.ensureActive()
                if (env.displayProbe() && env.desktopReady()) return@withTimeoutOrNull true
                delay(400)
            }
            @Suppress("UNREACHABLE_CODE") false
        }
        session.ensureActive()
        checkLocalized(ready == true) { AppText.get(R.string.napcat_display_missing) }
    }

    private suspend fun awaitLoginWindow(session: CancellableStartGate.Session, owned: Owned): NapCatWindow {
        var focusedOnce = false
        var lastFocusSuccessAt = 0L
        var lastFocusAttemptAt = 0L
        val window = withTimeoutOrNull(WINDOW_WAIT_MS) {
            while (owned.process.isAlive) {
                session.ensureActive()
                val windows = env.windowCandidates()
                val visible = windows.firstOrNull { it.viewable }
                if (visible != null) return@withTimeoutOrNull visible
                val candidate = windows.maxByOrNull { it.width * it.height }
                if (candidate != null) {
                    val now = System.nanoTime() / 1_000_000
                    val shouldTry = (!focusedOnce || now - lastFocusSuccessAt >= 5_000) &&
                        (lastFocusAttemptAt == 0L || now - lastFocusAttemptAt >= 1_500)
                    if (shouldTry) {
                        lastFocusAttemptAt = now
                        session.ensureActive()
                        if (env.focusWindow(candidate.id)) {
                            focusedOnce = true
                            lastFocusSuccessAt = now
                        }
                    }
                }
                delay(1_000)
            }
            null
        }
        session.ensureActive()
        if (window == null || !owned.process.isAlive) {
            throw LocalizedStateException(AppText.get(R.string.qq_window_timeout))
        }
        return window
    }

    private suspend fun delayGrace(session: CancellableStartGate.Session, owned: Owned) {
        if (env.graceMs > 0L) delay(env.graceMs)
        session.ensureActive()
        if (!owned.process.isAlive) {
            throw LocalizedStateException(AppText.get(R.string.qq_window_timeout))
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
                starting = false, error = AppText.get(R.string.napcat_exited, code)) }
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
    private suspend fun cleanupFailedStart(owned: Owned?, error: String?, waitMs: Long = CLEANUP_WAIT_MS) {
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
        NapCatStore.state.update { it.copy(starting = false, running = false, oneBotListening = false, error = error) }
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
                if (process == null) NapCatStore.state.update { it.copy(running = false, starting = false, oneBotListening = false) }
            }
        }
    }

    suspend fun close() {
        runCatching { stop() }
        env.close()
        cleanupScope.cancel()
    }

    companion object {
        private const val DISPLAY_WAIT_MS = 90_000L
        private const val WINDOW_WAIT_MS = 180_000L
        private const val GATE_CANCEL_WAIT_MS = 500L
        private const val TERMINATE_GRACE_MS = 1_000L
        private const val KILL_GRACE_MS = 1_000L
        private const val RECOVER_BUDGET_MS = 2_000L
        private const val CLEANUP_BUDGET_MS = 4_000L
        private const val CLEANUP_WAIT_MS = 4_500L
        private const val STOP_TOTAL_BUDGET_MS = 5_000L
    }
}
