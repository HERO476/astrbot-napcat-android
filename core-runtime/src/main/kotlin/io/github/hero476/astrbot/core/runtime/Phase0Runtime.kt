package io.github.hero476.astrbot.core.runtime

import android.content.Context
import io.github.hero476.astrbot.core.config.AppConfig
import io.github.hero476.astrbot.core.config.ConfigStore
import io.github.hero476.astrbot.core.logging.LogLine
import io.github.hero476.astrbot.core.logging.LogStore
import io.github.hero476.astrbot.core.model.DeviceInfo
import io.github.hero476.astrbot.core.model.OperationOutcome
import io.github.hero476.astrbot.core.model.RuntimeCommand
import io.github.hero476.astrbot.core.model.RuntimeSnapshot
import io.github.hero476.astrbot.core.model.RuntimeState
import io.github.hero476.astrbot.core.storage.StorageLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

interface RuntimeFacade {
    val snapshot: StateFlow<RuntimeSnapshot>
    val logs: StateFlow<List<LogLine>>
    val deviceInfo: DeviceInfo
    suspend fun execute(command: RuntimeCommand): OperationOutcome
}

/**
 * Phase 0 运行时装配：仅 PRoot + 测试脚本，不含 AstrBot/NapCat/QQ。
 */
class Phase0Runtime(context: Context) : RuntimeFacade {
    private val appContext = context.applicationContext
    private val layout = StorageLayout(appContext.filesDir)
    private val logStore = LogStore(layout.logFile)
    private val configStore = ConfigStore(layout.configDir)
    private val installer = RootfsInstaller(appContext, layout) { message ->
        logStore.append("rootfs", message)
    }
    private val launcher = ProotGuestLauncher(appContext, layout)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val engine = RuntimeEngine(
        launcher = launcher,
        prepareRootfs = { installer.ensureInstalled() },
        logStore = logStore,
        scope = scope,
    )

    override val snapshot: StateFlow<RuntimeSnapshot> = engine.snapshot
    override val logs: StateFlow<List<LogLine>> = logStore.lines
    override val deviceInfo: DeviceInfo = DeviceProbe.collect(appContext)

    init {
        val loaded = runCatching { configStore.load() }.getOrDefault(AppConfig())
        logStore.append("runtime", "Phase 0 运行时初始化（上次状态: ${loaded.lastKnownState}，schema=${loaded.schemaVersion}）")
        scope.launch {
            snapshot.drop(1).collect { snap ->
                val now = System.currentTimeMillis()
                runCatching {
                    configStore.save(
                        loaded.copy(
                            lastKnownState = snap.state.name,
                            lastRunAtMillis = if (snap.state == RuntimeState.RUNNING) now else loaded.lastRunAtMillis,
                        ),
                    )
                }
            }
        }
    }

    override suspend fun execute(command: RuntimeCommand): OperationOutcome = engine.execute(command)
}
