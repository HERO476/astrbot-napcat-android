package io.astrbot.android

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import io.astrbot.android.core.ProcessState
import io.astrbot.android.core.ServiceId
import io.astrbot.android.core.UpdateEntryAction
import io.astrbot.android.core.UpdateEntryPolicy
import io.astrbot.android.core.decideTakeover
import io.astrbot.android.core.isNapCatRelatedFailure
import io.astrbot.android.runtime.BackgroundRecovery
import io.astrbot.android.runtime.CompanionApkUpdater
import io.astrbot.android.runtime.CompanionUpdateRuntime
import io.astrbot.android.runtime.CompanionUpdateUiState
import io.astrbot.android.runtime.DesktopStore
import io.astrbot.android.runtime.NapCatStore
import io.astrbot.android.runtime.RuntimeService
import io.astrbot.android.runtime.RuntimeStore
import io.astrbot.android.runtime.refreshInstallationSafely
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal enum class CompanionScreen(val title: String, val icon: Int) {
    HOME("首页", R.drawable.ic_home),
    AI("AI 接入", R.drawable.ic_ai),
    QQ("QQ 接管", R.drawable.platform_qq),
    CHAT_SETTINGS_PRIVATE("好友私聊设置", R.drawable.ic_chat_private),
    CHAT_SETTINGS_GROUP("群聊设置", R.drawable.ic_tasks),
    PERSONA("人格", R.drawable.ic_persona),
    PERMISSIONS("权限", R.drawable.ic_notification),
    UPDATE("检查更新", R.drawable.ic_update),
    SETTINGS("设置", R.drawable.ic_settings);

    val isMain: Boolean get() = this in mainDestinations

    /** 导航栏短标签：一级入口能一眼区分私聊/群聊，同时避免窄屏底部栏过于拥挤。 */
    val navLabel: String get() = when (this) {
        CHAT_SETTINGS_PRIVATE -> "好友私聊"
        CHAT_SETTINGS_GROUP -> "群聊"
        else -> title
    }

    companion object {
        /** 左侧 rail 与窄屏底部栏共用的一级入口顺序。 */
        val mainDestinations: List<CompanionScreen> = listOf(
            HOME, AI, QQ, CHAT_SETTINGS_PRIVATE, CHAT_SETTINGS_GROUP, PERSONA, SETTINGS,
        )
    }
}

/** Adaptive layout breakpoints and shared layout metrics (1.0.5). */
internal enum class CompanionWidthClass { COMPACT, MEDIUM, EXPANDED }

internal val CompanionCompactBreakpoint = 600.dp
internal val CompanionExpandedBreakpoint = 840.dp
internal val CompanionMaxContentWidth = 1200.dp
internal val CompanionDialogMaxWidth = 560.dp
internal val CompanionMinTouchTarget = 48.dp

internal fun companionWidthClass(width: Dp): CompanionWidthClass = when {
    width < CompanionCompactBreakpoint -> CompanionWidthClass.COMPACT
    width < CompanionExpandedBreakpoint -> CompanionWidthClass.MEDIUM
    else -> CompanionWidthClass.EXPANDED
}

class MainActivity : LocalizedActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { ManagerTheme { Surface(Modifier.fillMaxSize()) { CompanionRoot(this@MainActivity) } } }
    }

    override fun onStart() {
        super.onStart()
        lifecycleScope.launch {
            refreshInstallationSafely(this@MainActivity, "MainActivity.onStart")
            val wanted = runCatching { BackgroundRecovery.hasDesiredServices(this@MainActivity) }.getOrDefault(false)
            if (wanted && RuntimeStore.owner == null) runCatching { RuntimeService.command(this@MainActivity, "reconcile") }
        }
    }
}

@Composable
private fun CompanionRoot(activity: MainActivity) {
    val context = LocalContext.current
    val manager by RuntimeStore.state.collectAsStateWithLifecycle()
    val napcat by NapCatStore.state.collectAsStateWithLifecycle()
    val desktop by DesktopStore.state.collectAsStateWithLifecycle()
    var screen by rememberSaveable { mutableStateOf(CompanionScreen.HOME) }
    var settingsSection by rememberSaveable { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var queuedNext by remember { mutableStateOf<String?>(null) }
    var queuedRequest by remember { mutableStateOf<String?>(null) }

    val providerRepo = remember { CompanionProviderRepository.shared(context) }
    val personaRepo = remember { CompanionPersonaRepository(context) }
    val updateRepo = remember { CompanionUpdateRuntime.repository(context) }
    val providerState by providerRepo.snapshot.collectAsStateWithLifecycle()
    val updateState by CompanionUpdateRuntime.state.collectAsStateWithLifecycle()
    val operationElapsed = rememberElapsedSeconds(manager.executing, manager.operationStartedAtMillis)
    val rootScope = rememberCoroutineScope()
    var personaState by remember { mutableStateOf(CompanionPersonaSnapshot()) }

    LaunchedEffect(Unit) {
        runCatching { providerRepo.refresh() }
        personaState = withContext(Dispatchers.IO) { runCatching { personaRepo.load() }.getOrDefault(CompanionPersonaSnapshot()) }
    }
    LaunchedEffect(screen, manager.completedOperation, manager.environmentInstalled) {
        if (screen == CompanionScreen.HOME || screen == CompanionScreen.PERSONA) {
            personaState = withContext(Dispatchers.IO) { runCatching { personaRepo.load() }.getOrDefault(CompanionPersonaSnapshot()) }
        }
        if (screen == CompanionScreen.AI) runCatching { providerRepo.refresh() }
    }
    LaunchedEffect(manager.completedOperation, queuedRequest) {
        if (queuedRequest != null && manager.completedOperation == queuedRequest) {
            val next = queuedNext
            queuedNext = null
            queuedRequest = null
            if (manager.error == null && next != null) {
                queuedRequest = runCatching { RuntimeService.command(activity, next) }.getOrNull()
            } else if (manager.error != null) {
                message = manager.error
            }
        }
    }

    fun takeover() {
        val failure = !napcat.running && isNapCatRelatedFailure(napcat.error, manager.error, manager.problem?.operation)
        val decision = decideTakeover(
            environmentInstalled = manager.environmentInstalled,
            componentsReady = manager.componentsReady,
            running = napcat.running,
            starting = napcat.starting || napcat.busy,
            busy = manager.busy,
            pendingRequest = queuedRequest != null || queuedNext != null,
            lastOperationFailed = failure,
        )
        // Always navigate to the QR page first; busy/running/failed taps only navigate.
        if (decision.openQrPage) openQr(activity, autoOpened = true)
        val action = decision.startupAction ?: return
        queuedNext = decision.queuedNext
        queuedRequest = runCatching { RuntimeService.command(activity, action) }
            .onFailure { message = it.message }.getOrNull()
        if (queuedRequest == null) queuedNext = null
    }

    fun requestLatestUpdate() {
        val r = updateState.result
        val decision = UpdateEntryPolicy.decide(
            hasResult = r != null,
            hasUpdate = r?.hasUpdate == true,
            state = r?.state.orEmpty(),
            downloadUrl = r?.downloadUrl.orEmpty(),
            checking = updateState.checking,
        )
        if (decision.action == UpdateEntryAction.DIRECT_DOWNLOAD && r != null) {
            CompanionApkUpdater.requestUpdate(context, r)
            settingsSection = null
            screen = CompanionScreen.UPDATE
        } else {
            message = decision.message
        }
    }

    BackHandler(enabled = screen != CompanionScreen.HOME || settingsSection != null) {
        if (settingsSection != null) settingsSection = null else screen = CompanionScreen.HOME
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val widthClass = companionWidthClass(maxWidth)
        val useRail = widthClass != CompanionWidthClass.COMPACT
        val mainDestinations = remember { CompanionScreen.mainDestinations }
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                Column(Modifier.fillMaxWidth().statusBarsPadding()) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = if (widthClass == CompanionWidthClass.EXPANDED) 24.dp else 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (screen != CompanionScreen.HOME || settingsSection != null) {
                            IconButton(onClick = {
                                if (settingsSection != null) settingsSection = null else screen = CompanionScreen.HOME
                            }, modifier = Modifier.sizeIn(minWidth = CompanionMinTouchTarget, minHeight = CompanionMinTouchTarget)) {
                                Icon(painterResource(R.drawable.ic_back), "返回", Modifier.size(20.dp))
                            }
                        } else {
                            Image(painterResource(R.drawable.app_logo), contentDescription = "伴星", modifier = Modifier.size(30.dp))
                        }
                        Column(Modifier.weight(1f)) {
                            Text(
                                if (settingsSection != null) settingsSection!! else screen.title,
                                style = MaterialTheme.typography.titleLarge,
                            )
                            if (screen == CompanionScreen.HOME) {
                                Text("伴星 · QQ AI 机器人随身运行", style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (updateState.hasUpdate) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier.clickable(enabled = updateState.hasUpdate) {
                                requestLatestUpdate()
                            },
                        ) {
                            Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (updateState.hasUpdate) {
                                    Box(Modifier.size(8.dp).background(Color(0xFFD93025), CircleShape))
                                }
                                Text(
                                    if (updateState.hasUpdate) "有新版本 ${versionLabel(updateState.result?.latestVersion)}" else "v${BuildConfig.VERSION_NAME}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (updateState.hasUpdate) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                        }
                    }
                    if (manager.busy) {
                        val stepSuffix = if (napcat.starting) " · ${napCatStartStepLabel(napcat.startStep)}（已用 ${rememberElapsedSeconds(napcat.starting, napcat.startStartedAtMillis)}s）" else ""
                        Text(
                            manager.phase.ifBlank { "处理中…" } + stepSuffix +
                                (if (manager.executing && manager.operationStartedAtMillis > 0L) " · 已用 ${operationElapsed}s" else ""),
                            Modifier.padding(horizontal = 16.dp),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
                    }
                }
            },
            bottomBar = {
                if (!useRail && screen.isMain && settingsSection == null) {
                    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Column {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            Row(Modifier.fillMaxWidth().navigationBarsPadding()) {
                                mainDestinations.forEach { destination ->
                                    val active = screen == destination
                                    Column(
                                        Modifier.weight(1f).heightIn(min = 56.dp).clickable { screen = destination; settingsSection = null }
                                            .padding(horizontal = 4.dp, vertical = 8.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Icon(painterResource(destination.icon), null, Modifier.size(22.dp),
                                            tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text(destination.navLabel, style = MaterialTheme.typography.labelSmall,
                                            textAlign = TextAlign.Center, maxLines = 2,
                                            color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }
                }
            },
        ) { padding ->
            Row(Modifier.fillMaxSize().padding(padding).imePadding()) {
                if (useRail && screen.isMain && settingsSection == null) {
                    NavigationRail(Modifier.fillMaxHeight().navigationBarsPadding()) {
                        Spacer(Modifier.height(8.dp))
                        mainDestinations.forEach { destination ->
                            val active = screen == destination
                            NavigationRailItem(
                                selected = active,
                                onClick = { screen = destination; settingsSection = null },
                                icon = { Icon(painterResource(destination.icon), null, Modifier.size(24.dp)) },
                                label = { Text(destination.navLabel, textAlign = TextAlign.Center) },
                                alwaysShowLabel = true,
                                modifier = Modifier.heightIn(min = 56.dp),
                            )
                        }
                    }
                }
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
                    Column(Modifier.widthIn(max = CompanionMaxContentWidth).fillMaxSize()) {
                        if (message != null) {
                            ManagerNotice("提示", message!!, false) { message = null }
                            Spacer(Modifier.height(6.dp))
                        }
                        when (screen) {
                            CompanionScreen.HOME -> HomeScreen(
                                layout = widthClass,
                                manager = manager, napcat = napcat, desktop = desktop,
                                provider = providerState, persona = personaState,
                                updateState = updateState,
                                onNavigate = { screen = it; settingsSection = null },
                                onTakeover = { takeover() },
                                onOpenQr = { openQr(context) },
                                onCheckUpdate = {
                                    rootScope.launch {
                                        val result = CompanionUpdateRuntime.manualCheck(context)
                                        message = result.message
                                    }
                                },
                                onGetUpdate = { requestLatestUpdate() },
                                onOpenRelease = {
                                    if (!CompanionUpdateRuntime.openReleasePage(context, updateState.result?.releaseUrl)) message = "无法打开浏览器"
                                },
                            )
                            CompanionScreen.AI -> AiScreen(context, providerRepo, providerState, layout = widthClass, onMessage = { message = it })
                            CompanionScreen.QQ -> QqScreen(
                                context = context, manager = manager, napcat = napcat, desktop = desktop, layout = widthClass,
                                onTakeover = { takeover() }, onMessage = { message = it },
                                onQueued = { queuedNext = it },
                                onNavigate = { screen = it; settingsSection = null },
                            )
                            CompanionScreen.CHAT_SETTINGS_PRIVATE -> ChatSettingsScreen(
                                context = context, manager = manager, napcat = napcat,
                                kind = io.astrbot.android.core.ChatKind.PRIVATE,
                                onTakeover = { takeover() }, onMessage = { message = it },
                            )
                            CompanionScreen.CHAT_SETTINGS_GROUP -> ChatSettingsScreen(
                                context = context, manager = manager, napcat = napcat,
                                kind = io.astrbot.android.core.ChatKind.GROUP,
                                onTakeover = { takeover() }, onMessage = { message = it },
                            )
                            CompanionScreen.PERSONA -> PersonaScreen(
                                context = context, repo = personaRepo, snapshot = personaState, layout = widthClass,
                                onRefresh = { personaState = withContext(Dispatchers.IO) { runCatching { personaRepo.load() }.getOrDefault(CompanionPersonaSnapshot()) } },
                                onMessage = { message = it },
                            )
                            CompanionScreen.PERMISSIONS -> PermissionsScreen(context)
                            CompanionScreen.UPDATE -> UpdateScreen(context, updateRepo, onMessage = { message = it })
                            CompanionScreen.SETTINGS -> SettingsScreen(
                                context = context, manager = manager, provider = providerState, persona = personaState,
                                updateState = updateState,
                                layout = widthClass,
                                section = settingsSection,
                                onSection = { settingsSection = it },
                                onNavigate = { screen = it; settingsSection = null },
                                onTakeover = { takeover() },
                                onMessage = { message = it },
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun openQr(context: Context, autoOpened: Boolean = false) {
    runCatching {
        context.startActivity(Intent(context, DesktopWebUiActivity::class.java)
            .putExtra(DesktopWebUiActivity.EXTRA_AUTO_OPENED, autoOpened))
    }
}

@Composable
private fun HomeScreen(
    layout: CompanionWidthClass,
    manager: io.astrbot.android.runtime.ManagerState,
    napcat: io.astrbot.android.runtime.NapCatState,
    desktop: io.astrbot.android.runtime.DesktopState,
    provider: ProviderSnapshot,
    persona: CompanionPersonaSnapshot,
    updateState: CompanionUpdateUiState,
    onNavigate: (CompanionScreen) -> Unit,
    onTakeover: () -> Unit,
    onOpenQr: () -> Unit,
    onCheckUpdate: () -> Unit,
    onGetUpdate: () -> Unit,
    onOpenRelease: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val batteryExempt = remember { mutableStateOf(false) }
    val notifications = remember { mutableStateOf(false) }
    val expanded = layout == CompanionWidthClass.EXPANDED
    val napcatElapsed = rememberElapsedSeconds(napcat.starting, napcat.startStartedAtMillis)
    LaunchedEffect(Unit) {
        batteryExempt.value = permissionBatteryExempt(context)
        notifications.value = permissionNotifications(context)
    }
    val permissionMissing = (if (!notifications.value) 1 else 0) + (if (!batteryExempt.value) 1 else 0)
    val astrbot = manager.services[ServiceId.ASTRBOT]
    val astrbotRunning = astrbot?.process == ProcessState.RUNNING
    val personaDefault = persona.defaultId ?: "可爱"
    val enabledModels = provider.models.count { it.enable }
    val totalModels = provider.models.size.ifZero(13)
    val keyCount = provider.sources.count { it.id in provider.keyConfigured }
    val connectivitySummary = aiHomeConnectivitySummary(provider)

    val runtimeCard: @Composable () -> Unit = {
        ManagerSection("运行环境") {
            StatusLine("环境状态", when {
                !manager.environmentInstalled -> "未初始化"
                !manager.componentsReady -> "基础环境已就绪，组件待完成"
                else -> "已就绪"
            }, good = manager.componentsReady)
            StatusLine("AstrBot", when {
                astrbot == null -> "未知"
                astrbotRunning -> "运行中"
                astrbot.desiredRunning && manager.error != null && !manager.busy -> "启动失败 / 未就绪"
                astrbot.desiredRunning -> "启动中 / 等待就绪"
                astrbot.process == ProcessState.CRASHED -> "异常退出"
                else -> "已停止"
            }, good = astrbotRunning)
            if (manager.versions.isNotEmpty()) {
                Text(
                    manager.versions.entries.take(4).joinToString(" · ") { "${it.key} ${it.value}" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                if (!manager.componentsReady) {
                    ManagerActionButton("一键准备运行环境", {
                        runCatching { RuntimeService.command(context, "initialize") }
                    }, Modifier.weight(1f), ActionTone.PRIMARY, enabled = !manager.busy)
                } else if (!astrbotRunning) {
                    ManagerActionButton("启动 AstrBot", {
                        runCatching { RuntimeService.command(context, "start", ServiceId.ASTRBOT) }
                    }, Modifier.weight(1f), ActionTone.START, enabled = !manager.busy)
                } else {
                    ManagerActionButton("停止 AstrBot", {
                        runCatching { RuntimeService.command(context, "stop", ServiceId.ASTRBOT) }
                    }, Modifier.weight(1f), ActionTone.STOP, enabled = !manager.busy)
                }
                if (manager.componentsReady && astrbot?.desiredRunning == true) {
                    ManagerActionButton("重启", {
                        runCatching { RuntimeService.command(context, "restart", ServiceId.ASTRBOT) }
                    }, Modifier.weight(1f), ActionTone.RESTART, enabled = !manager.busy)
                }
            }
        }
    }
    val qqCard: @Composable () -> Unit = {
        ManagerSection("QQ 扫码接管") {
            StatusLine("NapCat 包", if (napcat.configuration.programInstalled) "已就绪" else "未安装", napcat.configuration.programInstalled)
            StatusLine("Linux QQ", when {
                napcat.configuration.qqInstalled -> "已安装"
                desktop.configuration.qqInstalled -> "已安装"
                else -> "未安装（一键接管时自动下载校验）"
            }, napcat.configuration.qqInstalled || desktop.configuration.qqInstalled)
            StatusLine("登录状态", when {
                !napcat.onlineUin.isNullOrBlank() -> "已登录 · ${napcat.onlineUin}"
                napcat.running && napcat.qrScanned -> "已扫码，请在手机 QQ 上确认登录"
                napcat.running && napcat.qrExpired -> "二维码已过期，请到二维码页刷新"
                napcat.running -> "运行中，等待扫码登录（无窗口模式）"
                napcat.starting -> "启动中…（${napCatStartStepLabel(napcat.startStep)}）"
                else -> "未登录 / 未启动"
            }, !napcat.onlineUin.isNullOrBlank())
            StatusLine("运行状态", when {
                napcat.running -> "运行中"
                napcat.starting -> "启动中（${napCatStartStepLabel(napcat.startStep)}）"
                else -> "已停止"
            }, napcat.running)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PortBadge("OneBot 3001", napcat.oneBotListening)
                PortBadge("AstrBot 6199", napcat.astrBotListening)
            }
            if (!napcat.starting) napcat.error?.let { Text(it.take(220), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            if (napcat.starting) Text("${napCatStartStepLabel(napcat.startStep)} · 已用 ${napcatElapsed}s / 上限 120s",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!expanded) {
                ManagerActionButton("QQ 扫码接管", onTakeover, Modifier.fillMaxWidth(), ActionTone.PRIMARY, enabled = true)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                ManagerActionButton("打开二维码", onOpenQr, Modifier.weight(1f), ActionTone.NEUTRAL,
                    enabled = desktop.running || napcat.running || napcat.starting)
                ManagerActionButton("进入 QQ 接管", { onNavigate(CompanionScreen.QQ) }, Modifier.weight(1f), ActionTone.NEUTRAL)
            }
        }
    }
    val aiCard: @Composable () -> Unit = {
        ManagerSection("AI 提供商") {
            StatusLine("模型", "已启用 $enabledModels / $totalModels", enabledModels > 0)
            StatusLine("预置来源", "${provider.sources.size.ifZero(4)} 个 · 已配置密钥 $keyCount 个", keyCount > 0)
            StatusLine("连通测试", connectivitySummary.text, connectivitySummary.good)
            ManagerActionButton("管理 AI 接入", { onNavigate(CompanionScreen.AI) }, Modifier.fillMaxWidth(), ActionTone.NEUTRAL)
        }
    }
    val personaCard: @Composable () -> Unit = {
        ManagerSection("人格") {
            StatusLine("默认人格", personaDefault, true)
            StatusLine("预置人格", "${persona.presets.size.ifZero(22)} 个 · 自定义 ${persona.custom.size} 个", persona.dbReady)
            if (!persona.dbReady) Text("人格数据库尚未初始化：完成一键准备并启动一次 AstrBot 后可编辑", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            ManagerActionButton("管理人格", { onNavigate(CompanionScreen.PERSONA) }, Modifier.fillMaxWidth(), ActionTone.NEUTRAL)
        }
    }
    val updateCard: @Composable () -> Unit = {
        ManagerSection("检查更新") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (updateState.hasUpdate) {
                    Box(Modifier.size(10.dp).background(Color(0xFFD93025), CircleShape))
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        when {
                            updateState.hasUpdate -> "发现新版本 ${versionLabel(updateState.result?.latestVersion)}"
                            updateState.checking -> "正在检查更新…"
                            updateState.result?.state == "error" -> "上次检查失败"
                            updateState.result == null -> "尚未检查更新"
                            else -> "当前已是最新版本 v${BuildConfig.VERSION_NAME}"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "当前 v${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）· " +
                            (if (updateState.lastCheckedAtMillis > 0L) "上次检查 ${formatUpdateTime(updateState.lastCheckedAtMillis)}" else "点击检查更新"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            updateState.result?.message?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall,
                    color = if (updateState.result?.state == "error") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                ManagerActionButton(if (updateState.checking) "检查中…" else "检查更新", onCheckUpdate,
                    Modifier.weight(1f), ActionTone.PRIMARY, enabled = !updateState.checking && !manager.busy)
                ManagerActionButton(
                    if (updateState.hasUpdate && updateState.result?.downloadUrl?.isNotBlank() == true) {
                        "下载并更新到 ${versionLabel(updateState.result?.latestVersion)}"
                    } else "获取新版本",
                    onGetUpdate,
                    Modifier.weight(1f), if (updateState.hasUpdate) ActionTone.ACCENT else ActionTone.NEUTRAL,
                )
            }
            TouchTextButton(onClick = onOpenRelease) { Text("前往 GitHub") }
            Text("自动更新检查默认每天一次（可在设置中关闭）；点击「获取新版本」直接在当前应用内下载并校验更新包，未知来源授权、下载进度与安装确认均复用现有更新流程，不会静默安装。仅当 Release 无可用 APK 或下载失败时，才使用「前往 GitHub」手动下载。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    val permissionCard: @Composable () -> Unit = {
        ManagerSection("权限") {
            StatusLine("通知", if (notifications.value) "已授权" else "未授权", notifications.value)
            StatusLine("电池优化", if (batteryExempt.value) "已忽略" else "未忽略", batteryExempt.value)
            ManagerActionButton("权限引导", {
                scope.launch {
                    batteryExempt.value = permissionBatteryExempt(context)
                    notifications.value = permissionNotifications(context)
                    onNavigate(CompanionScreen.PERMISSIONS)
                }
            }, Modifier.fillMaxWidth(), ActionTone.NEUTRAL)
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = if (expanded) 24.dp else 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (permissionMissing > 0) {
            ManagerNotice("权限提示", "有 $permissionMissing 项关键权限未开启，可能影响后台运行与通知。点击查看权限引导", false) {
                onNavigate(CompanionScreen.PERMISSIONS)
            }
        }
        manager.error?.let { ManagerNotice("运行错误", it.take(200), true) { onNavigate(CompanionScreen.SETTINGS) } }
        if (expanded) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text("QQ 扫码接管", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("一键准备运行环境、下载校验 Linux QQ 并打开二维码桌面", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                ManagerActionButton("QQ 扫码接管", onTakeover, Modifier.widthIn(min = 220.dp).heightIn(min = 52.dp),
                    ActionTone.PRIMARY, enabled = true)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    runtimeCard()
                    qqCard()
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    aiCard()
                    personaCard()
                }
            }
            updateCard()
            permissionCard()
        } else {
            runtimeCard()
            qqCard()
            aiCard()
            personaCard()
            updateCard()
            permissionCard()
        }
    }
}

@Composable
internal fun StatusLine(label: String, value: String, good: Boolean? = null) {
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(label, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = when (good) {
                true -> Color(0xFF159B71)
                false -> MaterialTheme.colorScheme.error
                null -> MaterialTheme.colorScheme.onSurface
            },
        )
    }
}

@Composable
private fun PortBadge(label: String, ok: Boolean) {
    Surface(shape = RoundedCornerShape(6.dp),
        color = if (ok) Color(0x14159B71) else MaterialTheme.colorScheme.surfaceContainer) {
        Text("$label · ${if (ok) "监听" else "未监听"}",
            Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelSmall,
            color = if (ok) Color(0xFF159B71) else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun Int.ifZero(fallback: Int): Int = if (this == 0) fallback else this

internal fun formatUpdateTime(millis: Long): String =
    if (millis <= 0L) "尚未检查" else SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))

/** Normalizes a release tag for display so exactly one leading "v" is shown (never "vv1.0.7"). */
internal fun versionLabel(raw: String?): String {
    val clean = raw.orEmpty().trim().trimStart('v', 'V')
    return if (clean.isBlank()) "v${BuildConfig.VERSION_NAME}" else "v$clean"
}
