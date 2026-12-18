package io.astrbot.android.runtime

import android.content.Context
import io.astrbot.android.AppText
import io.astrbot.android.R
import io.astrbot.android.checkLocalized
import io.astrbot.android.core.SecretRedactor
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.TimeUnit

data class NapCatState(
    val configuration: NapCatConfiguration = NapCatConfiguration(),
    val running: Boolean = false, val starting: Boolean = false, val desired: Boolean = false,
    val oneBotListening: Boolean = false, val astrBotListening: Boolean = false,
    val onlineUin: String? = null, val busy: Boolean = false, val error: String? = null,
    val astrBotPlatform: Boolean = false,
)
object NapCatStore { val state = MutableStateFlow(NapCatState()) }

/**
 * Owns the Linux QQ process that carries NapCat. The foreground service keeps it
 * alive; the desktop (Xvfb/noVNC) must already be running because QQ is Electron.
 */
class NapCatEngine(private val context: Context, private val scope: CoroutineScope) {
    private val repository = NapCatRepository(context)
    private val desktop = DesktopRepository(context)
    private val runtime = BootstrapRuntime(context)
    private data class Owned(val process: Process, val session: String)
    private val lifecycle = Mutex()
    private var process: Owned? = null
    private var output: Job? = null
    private var monitor: Job? = null

    fun refresh() {
        NapCatStore.state.update {
            it.copy(configuration = repository.configuration(), desired = repository.desired(),
                astrBotPlatform = repository.hasAstrBotPlatform())
        }
    }

    suspend fun start() = withContext(Dispatchers.IO) { lifecycle.withLock { startLocked() } }

    private suspend fun startLocked() {
        if (process?.process?.isAlive == true) return
        repository.prepareAssets()
        stopLocked(cleanAll = false)
        // QQ install/update or a plain-QQ launch restores resources/app; re-apply the loader.
        repository.reconcileInjection()
        val configuration = repository.configuration()
        checkLocalized(configuration.programInstalled) { AppText.get(R.string.napcat_install_first) }
        checkLocalized(configuration.qqInstalled) { AppText.get(R.string.desktop_qq_install_first) }
        checkLocalized(configuration.injected) { AppText.get(R.string.napcat_inject_required) }
        // Leftovers from an earlier App process would own the port; never kill an unknown process.
        for (port in listOf(NapCatRepository.ONEBOT_PORT, NapCatRepository.WEBUI_PORT)) checkLocalized(runCatching {
            ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).use { true }
        }.getOrDefault(false)) { AppText.get(R.string.napcat_port_in_use, port) }
        NapCatStore.state.update { it.copy(starting = true, error = null) }
        val owned = try { awaitDisplay(); launch() } catch (failure: Throwable) {
            NapCatStore.state.update { it.copy(starting = false) }
            throw failure
        }
        // A live launcher alone does not mean the login/QR window is mapped. Wait for a real
        // viewable QQ window; if it starts hidden/unmapped, raise+map+focus it, then leave a
        // short grace window for Electron to paint the QR code before reporting running.
        val focused = java.util.concurrent.atomic.AtomicBoolean(false)
        val window = try {
            withTimeoutOrNull(180_000) {
                while (owned.process.isAlive) {
                    val windows = qqWindowCandidates()
                    val visible = windows.firstOrNull { it.viewable }
                    if (visible != null) return@withTimeoutOrNull visible
                    val candidate = windows.maxByOrNull { it.width * it.height }
                    if (candidate != null && focused.compareAndSet(false, true)) {
                        focusWindow(candidate.id)
                    }
                    delay(1000)
                }
                null
            }
        } catch (failure: Throwable) {
            cleanupFailedStart(owned, AppText.get(R.string.qq_window_timeout))
            throw failure
        }
        if (window == null || !owned.process.isAlive) {
            cleanupFailedStart(owned, AppText.get(R.string.qq_window_timeout))
            throw io.astrbot.android.LocalizedStateException(AppText.get(R.string.qq_window_timeout))
        }
        RuntimeStore.log(context, LogCategory.NAPCAT).append(
            "[QQ] login window mapped: ${window.id} ${window.width}x${window.height} \"${window.title}\"",
        )
        try {
            delay(3000)
            if (!owned.process.isAlive) {
                // QQ exited during the render grace period: terminate/recover and clear starting before throwing.
                cleanupFailedStart(owned, AppText.get(R.string.qq_window_timeout))
                throw io.astrbot.android.LocalizedStateException(AppText.get(R.string.qq_window_timeout))
            }
        } catch (failure: CancellationException) {
            cleanupFailedStart(owned, AppText.get(R.string.qq_window_timeout))
            throw failure
        }
        process = owned
        NapCatStore.state.update { it.copy(running = true, starting = false, error = null, oneBotListening = false) }
        output = scope.launch(Dispatchers.IO) {
            runCatching { owned.process.inputStream.bufferedReader().useLines { lines -> lines.forEach {
                RuntimeStore.log(context, LogCategory.NAPCAT).append("[QQ] ${SecretRedactor.redact(it)}")
            } } }
        }
        monitor = scope.launch(Dispatchers.IO) {
            var tick = 0
            while (isActive && process === owned && owned.process.isAlive) {
                val probe = runCatching { repository.probe(queryLogin = tick % 3 == 0) }.getOrNull()
                if (probe != null && process === owned) NapCatStore.state.update {
                    it.copy(oneBotListening = probe.oneBotListening, astrBotListening = probe.astrBotListening,
                        onlineUin = probe.onlineUin ?: it.onlineUin)
                }
                tick++
                delay(2000)
            }
            lifecycle.withLock {
                if (process === owned) {
                    process = null; monitor = null
                    val code = runCatching { owned.process.exitValue() }.getOrDefault(-1)
                    val previousOutput = output; output = null
                    RuntimeStore.log(context, LogCategory.NAPCAT).append("[QQ] launcher exited: $code")
                    runCatching { previousOutput?.cancelAndJoin() }
                    runCatching { desktop.recoverProcesses("qq", owned.session) }
                    NapCatStore.state.update { state -> state.copy(running = false, oneBotListening = false,
                        starting = false, error = AppText.get(R.string.napcat_exited, code)) }
                }
            }
        }
        refresh()
    }

    /** QQ is Electron: it needs Xvfb plus the x11vnc/noVNC desktop chain to be ready. */
    private suspend fun awaitDisplay() {
        val ready = withTimeoutOrNull(90_000) {
            while (true) {
                val result = runtime.execute("/usr/bin/env", "DISPLAY=:20", "XAUTHORITY=${DesktopRepository.GUEST}/Xauthority",
                    "/usr/bin/xdpyinfo", "-display", ":20", timeoutSeconds = 5)
                if (result.exitCode == 0 && DesktopStore.state.value.webUiReady) return@withTimeoutOrNull true
                delay(400)
            }
            @Suppress("UNREACHABLE_CODE") false
        }
        checkLocalized(ready == true) { AppText.get(R.string.napcat_display_missing) }
    }

    private data class QqWindow(val id: String, val width: Int, val height: Int, val viewable: Boolean, val title: String)

    private suspend fun qqWindowCandidates(): List<QqWindow> {
        val tree = runtime.execute("/usr/bin/env", "DISPLAY=:20", "XAUTHORITY=${DesktopRepository.GUEST}/Xauthority",
            "/usr/bin/xwininfo", "-root", "-tree", timeoutSeconds = 5)
        if (tree.exitCode != 0) return emptyList()
        val geometry = Regex("""(0x[0-9a-fA-F]+)\s+"([^"]*)"[^\n]*?\s(\d+)x(\d+)\+(-?\d+)\+(-?\d+)""")
        val result = mutableListOf<QqWindow>()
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
            result.add(QqWindow(id, width, height, viewable, title))
        }
        return result.distinctBy { it.id }
    }

    private suspend fun focusWindow(id: String): Boolean {
        desktop.prepareAssets()
        val result = runCatching {
            runtime.execute("/usr/bin/env", "DISPLAY=:20", "XAUTHORITY=${DesktopRepository.GUEST}/Xauthority",
                "/usr/bin/python3", "${DesktopRepository.GUEST}/window_focus.py", id, timeoutSeconds = 8)
        }.getOrNull()
        val ok = result?.exitCode == 0
        RuntimeStore.log(context, LogCategory.NAPCAT).append(
            "[QQ] focus window $id: ${if (ok) "ok" else "failed"} ${result?.output?.trim()?.take(160).orEmpty()}",
        )
        return ok
    }

    /** User-triggered retry from the QR page: raise/map/focus the QQ login window if present. */
    suspend fun focusLoginWindow(): Boolean = withContext(Dispatchers.IO) {
        val windows = qqWindowCandidates()
        val candidate = windows.firstOrNull { it.viewable } ?: windows.maxByOrNull { it.width * it.height } ?: return@withContext false
        focusWindow(candidate.id)
    }

    private suspend fun cleanupFailedStart(owned: Owned, error: String) {
        withContext(NonCancellable + Dispatchers.IO) {
            terminate(owned.process)
            runCatching { owned.process.inputStream.close() }
            runCatching { desktop.recoverProcesses("qq", owned.session) }
            NapCatStore.state.update { it.copy(starting = false, running = false, oneBotListening = false, error = error) }
        }
    }

    private fun launch(): Owned {
        val session = UUID.randomUUID().toString().replace("-", "")
        val started = runtime.processBuilder("/usr/bin/env",
            "ASTRBOT_DESKTOP_OWNER=${DesktopRepository.GUEST}",
            "ASTRBOT_DESKTOP_ROLE=qq",
            "ASTRBOT_DESKTOP_SESSION=$session",
            "/bin/bash", "${NapCatRepository.GUEST}/napcat.sh").start()
        return Owned(started, session)
    }

    suspend fun stop(): Unit = withContext(NonCancellable + Dispatchers.IO) { lifecycle.withLock { stopLocked(cleanAll = false) } }

    /** Recover QQ leftovers from an earlier App process that no record points at any more. */
    suspend fun cleanup() = withContext(NonCancellable + Dispatchers.IO) { lifecycle.withLock {
        stopLocked(cleanAll = true)
        refresh()
    } }

    private fun terminate(owned: Process?) {
        if (owned == null) return
        owned.destroy()
        if (!owned.waitFor(8, TimeUnit.SECONDS)) { owned.destroyForcibly(); owned.waitFor(3, TimeUnit.SECONDS) }
    }

    private suspend fun stopLocked(cleanAll: Boolean) {
        val owned = process; process = null
        monitor?.cancelAndJoin(); monitor = null
        val previousOutput = output; output = null
        try {
            terminate(owned?.process)
            runCatching { owned?.process?.inputStream?.close() }
            previousOutput?.cancel()
            if (cleanAll) withContext(Dispatchers.IO) { desktop.recoverProcesses("qq") }
            else owned?.let { withContext(Dispatchers.IO) { runCatching { desktop.recoverProcesses("qq", it.session) } } }
        } finally {
            NapCatStore.state.update { it.copy(running = false, starting = false, oneBotListening = false) }
        }
    }

    suspend fun close() {
        runCatching { stop() }
        repository.close()
    }
}
