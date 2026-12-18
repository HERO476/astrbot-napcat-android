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

    /** QQ is Electron: it needs the guest X display the desktop extension provides. */
    private suspend fun awaitDisplay() {
        val ready = withTimeoutOrNull(60_000) {
            while (true) {
                val result = runtime.execute("/usr/bin/env", "DISPLAY=:20", "XAUTHORITY=${DesktopRepository.GUEST}/Xauthority",
                    "/usr/bin/xdpyinfo", "-display", ":20", timeoutSeconds = 5)
                if (result.exitCode == 0) return@withTimeoutOrNull true
                delay(500)
            }
            @Suppress("UNREACHABLE_CODE") false
        }
        checkLocalized(ready == true) { AppText.get(R.string.napcat_display_missing) }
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
