package io.astrbot.android

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import io.astrbot.android.core.decideTakeover
import io.astrbot.android.core.isNapCatRelatedFailure
import io.astrbot.android.runtime.BackgroundRecovery
import io.astrbot.android.runtime.CompanionUpdateRuntime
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

    val isChat get() = this == CHAT_SETTINGS_PRIVATE || this == CHAT_SETTINGS_GROUP
    val isMain get() = this in mainDestinations

    companion object {
        val mainDestinations = listOf(HOME, AI, QQ, CHAT_SETTINGS_PRIVATE, CHAT_SETTINGS_GROUP, PERSONA, SETTINGS)
        val phoneDestinations = listOf(HOME, AI, QQ, CHAT_SETTINGS_PRIVATE, PERSONA)
    }
}

internal enum class CompanionWidthClass { COMPACT, MEDIUM, EXPANDED }

internal val CompanionCompactBreakpoint = 600.dp
internal val CompanionMaxContentWidth = 1200.dp
internal val CompanionDialogMaxWidth = 560.dp
internal val CompanionMinTouchTarget = 48.dp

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

    val restartWarning by CompanionRuntimeControl.restartWarning.collectAsStateWithLifecycle()
    val retryScope = rememberCoroutineScope()
    var retrying by remember { mutableStateOf(false) }
    restartWarning?.let { warning ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { if (!retrying) CompanionRuntimeControl.dismissWarning() },
            title = { androidx.compose.material3.Text("检查 AstrBot 运行状态") },
            text = { androidx.compose.material3.Text(warning) },
            confirmButton = {
                TouchTextButton(enabled = !manager.busy && !retrying, onClick = {
                    retrying = true
                    retryScope.launch {
                        try {
                            CompanionRuntimeControl.retryStart(context)
                                .onSuccess { message = "AstrBot 已恢复运行" }
                        } finally { retrying = false }
                    }
                }) { androidx.compose.material3.Text(if (retrying) "启动中…" else "重试启动") }
            },
            dismissButton = {
                TouchTextButton(enabled = !retrying, onClick = { CompanionRuntimeControl.dismissWarning() }) {
                    androidx.compose.material3.Text("稍后处理")
                }
            },
        )
    }

    val providerRepo = remember { CompanionProviderRepository.shared(context) }
    val personaRepo = remember { CompanionPersonaRepository(context) }
    val updateRepo = remember { CompanionUpdateRuntime.repository(context) }
    val providerState by providerRepo.snapshot.collectAsStateWithLifecycle()
    val updateState by CompanionUpdateRuntime.state.collectAsStateWithLifecycle()
    val operationElapsed = rememberElapsedSeconds(manager.executing, manager.operationStartedAtMillis)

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

    val goBack: () -> Unit = {
        if (settingsSection != null) settingsSection = null else screen = CompanionScreen.HOME
    }
    BackHandler(enabled = screen != CompanionScreen.HOME || settingsSection != null, onBack = goBack)
    val progress = if (manager.busy) {
        val stepSuffix = if (napcat.starting) " · ${napCatStartStepLabel(napcat.startStep)}（已用 ${rememberElapsedSeconds(napcat.starting, napcat.startStartedAtMillis)}s）" else ""
        manager.phase.ifBlank { "处理中…" } + stepSuffix +
            (if (manager.executing && manager.operationStartedAtMillis > 0L) " · 已用 ${operationElapsed}s" else "")
    } else null
    StarFrame(screen, settingsSection, updateState.hasUpdate,
        onBack = goBack, onSelect = { screen = it; settingsSection = null },
        progress = progress, message = message, onDismiss = { message = null },
    ) { widthClass ->
        when (screen) {
            CompanionScreen.HOME -> HomeScreen(
                layout = widthClass,
                manager = manager, napcat = napcat, desktop = desktop,
                provider = providerState, persona = personaState,
                onNavigate = { screen = it; settingsSection = null },
                onTakeover = { takeover() },
                onOpenQr = { openQr(context) },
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

private fun openQr(context: Context, autoOpened: Boolean = false) {
    runCatching {
        context.startActivity(Intent(context, DesktopWebUiActivity::class.java)
            .putExtra(DesktopWebUiActivity.EXTRA_AUTO_OPENED, autoOpened))
    }
}


internal fun formatUpdateTime(millis: Long): String =
    if (millis <= 0L) "尚未检查" else SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))

/** Normalizes a release tag for display so exactly one leading "v" is shown (never "vv1.0.7"). */
internal fun versionLabel(raw: String?): String {
    val clean = raw.orEmpty().trim().trimStart('v', 'V')
    return if (clean.isBlank()) "v${BuildConfig.VERSION_NAME}" else "v$clean"
}
