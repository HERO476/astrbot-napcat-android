package io.astrbot.android.runtime

import android.content.Context
import io.astrbot.android.AppText
import io.astrbot.android.LocalizedStateException
import io.astrbot.android.R
import io.astrbot.android.checkLocalized
import io.astrbot.android.core.CancellableStartGate
import io.astrbot.android.core.LoginProbeState
import io.astrbot.android.core.QR_LOGIN_TTL_MS
import io.astrbot.android.core.QqWindowMatcher
import io.astrbot.android.core.SecretRedactor
import io.astrbot.android.core.isQrCodeExpired
import io.astrbot.android.core.mergeOnlineUin
import io.astrbot.android.core.parseNapCatLogSignal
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

enum class NapCatStartMode { HEADLESS_NAPCAT, DIRECT_QQ }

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
    val lastStartAtMillis: Long = 0L,
    val qrCodeReady: Boolean = false,
    val qrExpired: Boolean = false,
    val qrScanned: Boolean = false,
    val qrCodeModifiedAt: Long = 0L,
    val webUiListening: Boolean = false,
    val recentLog: List<String> = emptyList(),
)
object NapCatStore { val state = MutableStateFlow(NapCatState()) }

/** Applies one NapCat output line to state; returns the updated state plus an audit line when logout clears an account. */
internal fun applyNapCatLogLine(state: NapCatState, redactedLine: String): Pair<NapCatState, String?> {
    val signal = parseNapCatLogSignal(redactedLine)
    var next = state.copy(recentLog = (state.recentLog + redactedLine).takeLast(20))
    when {
        signal.qrScanned -> next = next.copy(qrScanned = true, qrExpired = false)
        signal.qrExpired -> next = next.copy(qrExpired = true, qrScanned = false)
        signal.qrFresh || signal.loggedInEvent -> next = next.copy(qrScanned = false, qrExpired = false)
    }
    var auditLine: String? = null
    if (signal.loggedOutEvent) {
        val previous = state.onlineUin?.takeIf { it.isNotBlank() }
        next = next.copy(onlineUin = null, qrScanned = false, qrExpired = false)
        if (previous != null) {
            auditLine = "[QQ] login state: none (previous=$previous, state=LOGGED_OUT, source=log)"
        }
    }
    return next to auditLine
}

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
    val startMode: NapCatStartMode get() = NapCatStartMode.DIRECT_QQ
    fun stepLabel(step: NapCatStartStep): String = step.name
    fun startTimeoutMessage(seconds: Long, step: NapCatStartStep): String = "QQ startup timed out after ${seconds}s at ${step.name}"
    fun windowTimeoutMessage(step: NapCatStartStep): String = "QQ window did not become ready at ${step.name}"
    fun processExitedMessage(step: NapCatStartStep, exitCode: Int, tail: List<String>): String =
        "QQ/NapCat exited (code $exitCode) during ${step.name}" + if (tail.isNotEmpty()) ": ${tail.last()}" else ""
    /** NapCat.Shell is headless: readiness is QR generation / WebUI / OneBot, not an X11 window. */
    fun napCatQrCodePresent(): Boolean = false
    fun napCatQrCodeModifiedAt(): Long = 0L
    fun napCatQrCodeAvailable(sinceMillis: Long): Boolean {
        val modified = napCatQrCodeModifiedAt()
        return napCatQrCodePresent() && (modified <= 0L || modified > sinceMillis)
    }
    fun clearQrCode() = Unit
    fun rememberAccount(account: String) = Unit
    fun reportAccountAbnormal(reason: String) = Unit
    fun reportAccountOk() = Unit
    fun napCatHeadlessReady(): Boolean = false
    fun launchCommandDescription(): String = ""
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
    private val guestEnv = arrayOf("/usr/bin/env", "DISPLAY=:20", "XAUTHORITY=${DesktopRepository.GUEST}/Xauthority")

    override val startMode: NapCatStartMode = NapCatStartMode.HEADLESS_NAPCAT

    override fun prepareAssets() = repository.prepareAssets()
    override fun reconcileInjection() = repository.reconcileInjection()
    override fun configuration(): NapCatConfiguration = repository.configuration()
    override fun portAvailable(port: Int): Boolean = runCatching {
        ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).use { true }
    }.getOrDefault(false)

    override suspend fun displayProbe(): Boolean = runCatching {
        runtime.execute(*guestEnv, "/usr/bin/xdpyinfo", "-display", ":20", timeoutSeconds = 5).exitCode == 0
    }.getOrDefault(false)

    override fun desktopReady(): Boolean = DesktopStore.state.value.webUiReady

    override fun napCatQrCodePresent(): Boolean = repository.qrCodeAvailable()

    override fun napCatQrCodeModifiedAt(): Long = repository.qrCodeModifiedAt()

    override fun napCatQrCodeAvailable(sinceMillis: Long): Boolean = repository.qrCodeAvailable(sinceMillis)

    override fun clearQrCode() { runCatching { repository.clearQrCode() } }

    override fun rememberAccount(account: String) { repository.rememberAccount(account) }

    override fun reportAccountAbnormal(reason: String) {
        runCatching {
            val guard = AccountProtectionRepository(context)
            val cooldown = guard.loadConfig().limits.abnormalCooldownSeconds
            guard.reportAbnormal(reason, cooldown)
        }
    }

    override fun reportAccountOk() {
        runCatching { AccountProtectionRepository(context).reportOk() }
    }

    override fun napCatHeadlessReady(): Boolean =
        portListening(NapCatRepository.WEBUI_PORT) || portListening(NapCatRepository.ONEBOT_PORT)

    override fun launchCommandDescription(): String =
        "DISPLAY=:20 XAUTHORITY=${DesktopRepository.GUEST}/Xauthority NAPCAT_WORKDIR=${NapCatRepository.GUEST}/program " +
            "NAPCAT_DISABLE_MULTI_PROCESS=1 NAPCAT_DISABLE_PIPE=1 /bin/bash ${NapCatRepository.GUEST}/napcat.sh " +
            "(QQ ${DesktopRepository.GUEST}/qq/opt/QQ/qq)"

    override fun processExitedMessage(step: NapCatStartStep, exitCode: Int, tail: List<String>): String =
        AppText.get(R.string.napcat_process_exited_step, stepLabel(step), exitCode,
            tail.lastOrNull()?.takeIf { it.isNotBlank() }?.let { "：$it" }.orEmpty())

    private fun portListening(port: Int): Boolean = runCatching {
        java.net.Socket().use { it.connect(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 300); true }
    }.getOrDefault(false)

    override suspend fun windowCandidates(): List<NapCatWindow> {
        val ps = runCatching {
            runtime.execute("/bin/sh", "-lc", "ps -eo pid=,ppid=,args= 2>/dev/null || true", timeoutSeconds = 5)
        }.getOrNull()
        val qqPids = QqWindowMatcher.qqProcessIds(ps?.output.orEmpty())
        val tree = runtime.execute(*guestEnv, "/usr/bin/xwininfo", "-root", "-tree", timeoutSeconds = 5)
        if (tree.exitCode != 0) return emptyList()
        val parsed = QqWindowMatcher.parseTree(tree.output).filter { it.width >= 120 && it.height >= 120 }
        val result = mutableListOf<NapCatWindow>()
        for (window in parsed.take(32)) {
            val properties = runCatching {
                runtime.execute(*guestEnv, "/usr/bin/xprop", "-id", window.id,
                    "WM_CLASS", "_NET_WM_PID", "WM_NAME", "_NET_WM_NAME", timeoutSeconds = 4)
            }.getOrNull()
            val props = if (properties?.exitCode == 0) QqWindowMatcher.parseXprop(properties.output) else emptyMap()
            val pid = QqWindowMatcher.windowPid(props)
            val title = props["_NET_WM_NAME"]?.trim('"') ?: props["WM_NAME"]?.trim('"') ?: window.title
            val className = props["WM_CLASS"] ?: window.className
            val enriched = window.copy(title = title, className = className)
            if (!QqWindowMatcher.matches(enriched, pid, qqPids)) continue
            val info = runtime.execute(*guestEnv, "/usr/bin/xwininfo", "-id", window.id, timeoutSeconds = 5)
            val viewable = info.exitCode == 0 && QqWindowMatcher.isViewable(info.output)
            result.add(NapCatWindow(window.id, window.width, window.height, viewable, title))
        }
        return result.distinctBy { it.id }
    }

    override suspend fun focusWindow(id: String): Boolean {
        desktop.prepareAssets()
        val focus: suspend () -> Pair<Boolean, String> = {
            val result = runCatching {
                runtime.execute(*guestEnv, "/usr/bin/python3", "${DesktopRepository.GUEST}/window_focus.py", id, timeoutSeconds = 8)
            }.getOrNull()
            val ok = result?.exitCode == 0
            ok to result?.output?.trim()?.take(160).orEmpty()
        }
        var (ok, output) = focus()
        if (!ok) {
            delay(250)
            val retry = focus()
            ok = retry.first
            output = retry.second
        }
        repositoryLogger().append("[QQ] focus window $id: ${if (ok) "ok" else "failed"} $output")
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

    private class ProcessExited(val step: NapCatStartStep, val exitCode: Int) : Exception()

    private suspend fun startManaged(session: CancellableStartGate.Session) {
        var committed = false
        var owned: Owned? = null
        var drainJob: Job? = null
        val startedAtWall = System.currentTimeMillis()
        val startedAtNanos = System.nanoTime()
        val totalTimeoutMs = env.startTotalTimeoutMs.coerceAtLeast(1L)
        val deadlineNanos = startedAtNanos + totalTimeoutMs * 1_000_000L
        var currentStep = NapCatStartStep.PREPARING
        runCatching { env.clearQrCode() }
        NapCatStore.state.update { it.copy(qrCodeReady = false, qrExpired = false, qrScanned = false, qrCodeModifiedAt = 0L,
            webUiListening = false, recentLog = emptyList(), lastStartAtMillis = startedAtWall, onlineUin = null) }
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
            logLine("[QQ] launch command: ${env.launchCommandDescription()}")
            val launched = launch()
            owned = launched
            activeOwned.set(launched)
            // Drain stdout/stderr immediately: NapCat/QQ can log during startup and the pipe is
            // bounded; waiting for window detection before reading can block the process.
            drainJob = scope.launch(Dispatchers.IO) {
                runCatching {
                    launched.process.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line -> logLine("[QQ] $line") }
                    }
                }
            }
            ensureStartActive(session, deadlineNanos, currentStep, startedAtNanos)
            currentStep = NapCatStartStep.WAITING_LOGIN_WINDOW
            beginStartStep(session, deadlineNanos, currentStep, startedAtWall, startedAtNanos)
            if (env.startMode == NapCatStartMode.HEADLESS_NAPCAT) {
                // NapCat.Shell is headless (no QQ GUI window); wait for a fresh QR or service readiness.
                awaitHeadlessReady(session, launched, deadlineNanos, startedAtNanos, startedAtWall)
            } else {
                // Plain-QQ fallback: a live launcher alone does not mean the login window is mapped.
                val window = awaitLoginWindow(session, launched, deadlineNanos, startedAtNanos)
                logLine("[QQ] login window mapped: ${window.id} ${window.width}x${window.height} \"${window.title}\"")
            }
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
                        oneBotListening = it.oneBotListening, onlineUin = null, startStep = null, startStartedAtMillis = 0L,
                        lastStartDurationMs = elapsed, lastStartAtMillis = startedAtWall,
                        qrCodeReady = env.napCatQrCodeAvailable(startedAtWall), qrExpired = false, qrScanned = false,
                        qrCodeModifiedAt = env.napCatQrCodeModifiedAt(), webUiListening = env.napCatHeadlessReady()) }
                    true
                }
            }
            if (!committedHere) throw CancellationException("Start cancelled")
            activeOwned.set(null)
            synchronized(control) {
                if (process === launched) output = drainJob else drainJob?.cancel()
            }
            val monitorJob = scope.launch(Dispatchers.IO) { monitorLoop(launched, startedAtWall) }
            synchronized(control) { if (process === launched) monitor = monitorJob else monitorJob.cancel() }
            refresh()
        } catch (failure: Throwable) {
            if (!committed) {
                // Consume stdout/stderr before terminate()/closeStream() so buffered tail lines are kept.
                withContext(NonCancellable) {
                    withTimeoutOrNull(DRAIN_WAIT_MS) { drainJob?.join() }
                }
                val pending = activeOwned.get() ?: owned
                val error = when (failure) {
                    is ProcessExited -> {
                        val tail = NapCatStore.state.value.recentLog.takeLast(ERROR_TAIL_LINES)
                        logLine("[QQ] process exited at ${env.stepLabel(failure.step)} code=${failure.exitCode}")
                        env.processExitedMessage(failure.step, failure.exitCode, tail)
                    }
                    // A watchdog timeout may already have written the timeout reason/step; preserve it.
                    is CancellationException -> NapCatStore.state.value.error
                    else -> failure.userFacingMessage() ?: env.startTimeoutMessage((totalTimeoutMs / 1000).coerceAtLeast(1), currentStep)
                }
                cleanupFailedStart(pending, error, startedAtWall)
                withContext(NonCancellable) {
                    if (pending != null) withTimeoutOrNull(DRAIN_WAIT_MS) { drainJob?.join() }
                    drainJob?.cancel()
                }
                if (failure is ProcessExited) throw LocalizedStateException(error ?: AppText.get(R.string.napcat_operation_failed))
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

    private fun logLine(line: String) {
        val redacted = SecretRedactor.redact(line)
        env.log(redacted)
        var auditLine: String? = null
        NapCatStore.state.update { state ->
            val (next, audit) = applyNapCatLogLine(state, redacted)
            auditLine = audit
            next
        }
        auditLine?.let { audit ->
            val redactedAudit = SecretRedactor.redact(audit)
            env.log(redactedAudit)
            runCatching { env.reportAccountAbnormal("LOGGED_OUT") }
            env.log("[account-guard] 检测到 LOGGED_OUT：已暂停发送与自动重连，冷却后再试")
            NapCatStore.state.update { state ->
                state.copy(recentLog = (state.recentLog + redactedAudit).takeLast(RECENT_LOG_LINES))
            }
        }
    }

    private fun processExited(owned: Owned, step: NapCatStartStep): Nothing {
        val code = runCatching { owned.process.exitValue() }.getOrDefault(-1)
        throw ProcessExited(step, code)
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
        logLine("[QQ] start timeout step=${env.stepLabel(step)} after ${elapsedMs}ms")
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

    /** NapCat.Shell (headless) is ready once it produced a QR or opened its WebUI/OneBot port. */
    private suspend fun awaitHeadlessReady(
        session: CancellableStartGate.Session,
        owned: Owned,
        deadlineNanos: Long,
        startedAtNanos: Long,
        startedAtWall: Long,
    ) {
        val budget = minOf(WINDOW_WAIT_MS, remainingMs(deadlineNanos))
        if (budget <= 0L) throw startTimeout(NapCatStartStep.WAITING_LOGIN_WINDOW, startedAtNanos)
        val ready = withTimeoutOrNull(budget) {
            while (owned.process.isAlive) {
                ensureStartActive(session, deadlineNanos, NapCatStartStep.WAITING_LOGIN_WINDOW, startedAtNanos)
                if (env.napCatQrCodeAvailable(startedAtWall) || env.napCatHeadlessReady()) return@withTimeoutOrNull true
                ensureStartActive(session, deadlineNanos, NapCatStartStep.WAITING_LOGIN_WINDOW, startedAtNanos)
                delay(400)
            }
            false
        }
        session.ensureActive()
        currentCoroutineContext().ensureActive()
        if (!owned.process.isAlive) processExited(owned, NapCatStartStep.WAITING_LOGIN_WINDOW)
        if (ready != true) throw startTimeout(NapCatStartStep.WAITING_LOGIN_WINDOW, startedAtNanos)
        logLine("[QQ] NapCat headless ready: qr=${env.napCatQrCodeAvailable(startedAtWall)} " +
            "mtime=${env.napCatQrCodeModifiedAt()} since=$startedAtWall service=${env.napCatHeadlessReady()} " +
            "last=${NapCatStore.state.value.recentLog.lastOrNull()?.take(160).orEmpty()}")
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
        var loggedSlowProbe = false
        val budget = minOf(WINDOW_WAIT_MS, remainingMs(deadlineNanos))
        if (budget <= 0L) throw startTimeout(NapCatStartStep.WAITING_LOGIN_WINDOW, startedAtNanos)
        val window = withTimeoutOrNull(budget) {
            while (owned.process.isAlive) {
                ensureStartActive(session, deadlineNanos, NapCatStartStep.WAITING_LOGIN_WINDOW, startedAtNanos)
                if (!loggedSlowProbe && (System.nanoTime() - startedAtNanos) / 1_000_000L >= WINDOW_RETRY_LOG_MS) {
                    loggedSlowProbe = true
                    logLine("[QQ] 60s without visible QQ window; retrying PID/WM_CLASS window detection and focus")
                }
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
            if (!owned.process.isAlive) processExited(owned, NapCatStartStep.WAITING_LOGIN_WINDOW)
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
            processExited(owned, NapCatStartStep.WAITING_RENDER)
        }
    }

    private suspend fun monitorLoop(owned: Owned, startedAtWall: Long) {
        var tick = 0
        var guardReported = ""
        while (currentCoroutineContext().isActive) {
            val alive = synchronized(control) { process === owned && owned.process.isAlive }
            if (!alive) break
            val notLoggedIn = NapCatStore.state.value.onlineUin.isNullOrBlank()
            val queryLogin = notLoggedIn || tick % 3 == 0
            val probe = runCatching { env.probe(queryLogin = queryLogin) }.getOrNull()
            val qrReady = runCatching { env.napCatQrCodeAvailable(startedAtWall) }.getOrDefault(false)
            val serviceReady = runCatching { env.napCatHeadlessReady() }.getOrDefault(false)
            val qrModified = runCatching { env.napCatQrCodeModifiedAt() }.getOrDefault(0L)
            if (probe != null) {
                var previousUin: String? = null
                synchronized(control) {
                    if (process === owned) {
                        previousUin = NapCatStore.state.value.onlineUin
                        val now = System.currentTimeMillis()
                        NapCatStore.state.update {
                            val mergedUin = mergeOnlineUin(it.onlineUin, probe.loginState, probe.onlineUin)
                            val loggedIn = !mergedUin.isNullOrBlank()
                            val newQrFile = qrModified > 0L && qrModified != it.qrCodeModifiedAt
                            val expired = if (loggedIn) false else if (newQrFile) false
                                else it.qrExpired || isQrCodeExpired(qrModified, now, QR_LOGIN_TTL_MS)
                            val scanned = if (loggedIn || newQrFile) false else it.qrScanned
                            it.copy(oneBotListening = probe.oneBotListening, astrBotListening = probe.astrBotListening,
                                onlineUin = mergedUin,
                                qrCodeReady = qrReady && !loggedIn, qrExpired = expired, qrScanned = scanned,
                                qrCodeModifiedAt = if (qrModified > 0L) qrModified else it.qrCodeModifiedAt,
                                webUiListening = serviceReady)
                        }
                        val currentUin = NapCatStore.state.value.onlineUin
                        if (!currentUin.isNullOrBlank() && currentUin != previousUin) {
                            // Persist the account automatically so update/restart uses fast login (-q uin)
                            // without requiring the user to tap “登录后应用账号”.
                            runCatching { env.rememberAccount(currentUin) }
                                .onFailure { logLine("[QQ] failed to persist account number: ${it.javaClass.simpleName}") }
                        }
                        if (probe.loginState != LoginProbeState.UNKNOWN && currentUin != previousUin) {
                            logLine("[QQ] login state: ${currentUin ?: "none"} " +
                                "(previous=${previousUin ?: "none"}, state=${probe.loginState}, " +
                                "source=${probe.loginSource ?: "none"})")
                        }
                        if (!currentUin.isNullOrBlank()) {
                            if (guardReported != "ok") {
                                runCatching { env.reportAccountOk() }
                                guardReported = "ok"
                            }
                        } else if (probe.loginState == LoginProbeState.LOGGED_OUT && guardReported != "abnormal") {
                            runCatching { env.reportAccountAbnormal("LOGGED_OUT") }
                            guardReported = "abnormal"
                            logLine("[account-guard] 检测到 LOGGED_OUT：已暂停发送与自动重连，冷却后再试")
                        }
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
        logLine("[QQ] launcher exited: $code")
        val hadLogin = !NapCatStore.state.value.onlineUin.isNullOrBlank()
        if (code != 0 || hadLogin) {
            runCatching { env.reportAccountAbnormal("PROCESS_EXITED") }
            logLine("[account-guard] QQ 进程异常退出（code=$code）：已暂停发送与自动重连，冷却后再试")
        }
        runCatching { previousOutput?.cancelAndJoin() }
        runCatching { env.clearQrCode() }
        recoverBounded(owned.session, all = false, budgetMs = RECOVER_BUDGET_MS)
        synchronized(control) {
            if (process == null) {
                val exitMessage = runCatching { AppText.get(R.string.napcat_exited, code) }.getOrDefault("QQ exited: $code")
                NapCatStore.state.update { state -> state.copy(running = false, oneBotListening = false,
                    onlineUin = null, starting = false, startStep = null, startStartedAtMillis = 0L, qrCodeReady = false,
                    qrExpired = false, qrScanned = false, qrCodeModifiedAt = 0L,
                    webUiListening = false, error = exitMessage) }
            }
        }
    }

    /** User-triggered retry from the QR page: raise/map/focus the QQ login window if present. */
    suspend fun focusLoginWindow(): Boolean = withContext(Dispatchers.IO) {
        if (env.startMode == NapCatStartMode.HEADLESS_NAPCAT) {
            val since = NapCatStore.state.value.lastStartAtMillis
            return@withContext env.napCatQrCodeAvailable(since) || env.napCatHeadlessReady()
        }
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
            it.copy(starting = false, running = false, oneBotListening = false, onlineUin = null, error = finalError,
                startStep = null, startStartedAtMillis = 0L, qrCodeReady = false, qrExpired = false, qrScanned = false,
                qrCodeModifiedAt = 0L, webUiListening = false, lastStartDurationMs = duration ?: it.lastStartDurationMs)
        }
        runCatching { env.clearQrCode() }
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
        runCatching { env.clearQrCode() }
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
            runCatching { env.clearQrCode() }
            synchronized(control) {
                if (process == null) NapCatStore.state.update { it.copy(running = false, starting = false, oneBotListening = false,
                    onlineUin = null, startStep = null, startStartedAtMillis = 0L, qrCodeReady = false, qrExpired = false,
                    qrScanned = false, qrCodeModifiedAt = 0L, webUiListening = false) }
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
        private const val DRAIN_WAIT_MS = 1_000L
        private const val RECENT_LOG_LINES = 20
        private const val ERROR_TAIL_LINES = 3
        private const val WINDOW_RETRY_LOG_MS = 60_000L
    }
}
