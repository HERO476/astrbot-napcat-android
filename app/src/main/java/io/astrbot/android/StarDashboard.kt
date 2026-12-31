package io.astrbot.android

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.astrbot.android.core.ProcessState
import io.astrbot.android.core.ServiceId
import io.astrbot.android.runtime.*

@Composable
internal fun StatusLine(label: String, value: String, good: Boolean? = null) {
    val colors = MaterialTheme.colorScheme
    val tint = when (good) {
        true -> colors.tertiary
        false -> colors.onSurfaceVariant
        null -> colors.onSurface
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val horizontalMinimum = if (label.length > 14) 410.dp else 265.dp
        if (maxWidth < horizontalMinimum * fontScale) {
            Column {
                Text(label, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                Text(value, style = MaterialTheme.typography.bodyMedium, color = tint, fontWeight = FontWeight.Medium)
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(label, Modifier.weight(.38f), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                Text(value, Modifier.weight(.62f), style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.End, color = tint, fontWeight = FontWeight.Medium)
            }
        }
    }
}

// A small vector sky drawn in dp so it stays sharp at every screen density.
@Composable
private fun Orbit(modifier: Modifier) {
    Canvas(modifier) {
        val unit = size.minDimension / 100f
        val ice = Color(0xFFCCDCFF)
        fun star(x: Float, y: Float, r: Float, tint: Color) {
            val cx = x * unit
            val cy = y * unit
            val a = r * unit
            drawPath(Path().apply {
                moveTo(cx, cy - a)
                quadraticTo(cx + .16f*a, cy - .12f*a, cx + a, cy)
                quadraticTo(cx + .16f*a, cy + .12f*a, cx, cy + a)
                quadraticTo(cx - .16f*a, cy + .12f*a, cx - a, cy)
                quadraticTo(cx - .16f*a, cy - .12f*a, cx, cy - a)
            }, tint)
        }
        drawCircle(Brush.radialGradient(listOf(Color(0xAA93B6FF), Color.Transparent), center, unit * 50), unit * 50)
        rotate(-25f) {
            drawOval(ice.copy(alpha = .55f), Offset(1*unit, 34*unit), Size(98*unit, 32*unit), style = Stroke(unit))
            drawCircle(Color(0xFFFFDB84), 3*unit, Offset(7*unit, 42*unit))
        }
        drawCircle(Brush.linearGradient(listOf(Color(0xFFF8FAFF), Color(0xFF94B3FF), Color(0xFF536AD9)),
            Offset(34*unit, 24*unit), Offset(64*unit, 79*unit)), 28*unit)
        rotate(-25f) {
            drawArc(Color(0xFFE5EEFF), 0f, 180f, false, Offset(unit, 34*unit), Size(98*unit, 32*unit), style = Stroke(1.6f*unit))
        }
        star(75f, 18f, 9f, Color(0xFFFFDA85))
        star(18f, 29f, 4f, ice)
        star(84f, 72f, 4f, ice)
        drawCircle(ice, 1.5f*unit, Offset(35*unit, 12*unit))
        drawCircle(ice, 1.2f*unit, Offset(17*unit, 88*unit))
    }
}

@Composable
private fun RuntimePanel(manager: ManagerState) {
    val context = LocalContext.current
    val service = manager.services[ServiceId.ASTRBOT]
    val running = service?.process == ProcessState.RUNNING
    val ready = manager.componentsReady
    val failed = service?.process == ProcessState.CRASHED ||
        (service?.desiredRunning == true && manager.error != null && !manager.busy && !running)
    val title = when {
        running -> "机器人运行中"
        failed -> "启动异常"
        !ready && manager.busy -> "正在处理任务"
        !ready -> if (manager.environmentInstalled) "组件待安装" else "环境尚未初始化"
        service?.process == ProcessState.STOPPING -> "正在停止"
        service?.desiredRunning == true -> "正在启动"
        else -> "机器人已停止"
    }
    val hint = when {
        failed -> "请查看下方的错误提示"
        !manager.environmentInstalled -> "首次使用，请先准备运行环境"
        !ready -> "基础环境已安装，继续准备组件"
        else -> "本地环境已就绪"
    }
    var showVersions by rememberSaveable { mutableStateOf(false) }
    var storageAdvice by remember { mutableStateOf<RuntimeStorageAdvice?>(null) }
    fun dispatch(operation: String, serviceId: ServiceId? = null) {
        val advice = RuntimeStorageAdvice.beforeOperation(context, operation)
        if (advice?.shouldWarn == true) {
            storageAdvice = advice
            return
        }
        runCatching {
            if (serviceId == null) RuntimeService.command(context, operation)
            else RuntimeService.command(context, operation, serviceId)
        }.onFailure { toast(context, it.message ?: "运行指令发送失败") }
    }
    Surface(shape = RoundedCornerShape(24.dp), color = Color(0xFF182956), contentColor = Color.White) {
        Column(Modifier.fillMaxWidth().background(Brush.linearGradient(
            listOf(Color(0xFF14234C), Color(0xFF253D83), Color(0xFF485DBA))))
            .padding(if (LocalStarWindow.current.tablet) 22.dp else 18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        Box(Modifier.size(8.dp).background(when {
                            running -> Color(0xFF7EEACB)
                            failed -> Color(0xFFFFAAA9)
                            else -> Color(0xFFFFD68A)
                        }, CircleShape))
                        Text("AstrBot", style = MaterialTheme.typography.labelLarge, color = Color(0xFFDCE6FF))
                    }
                    Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
                    Text(hint, style = MaterialTheme.typography.bodySmall, color = Color(0xFFDCE6FF))
                }
                val window = LocalStarWindow.current
                if (LocalDensity.current.fontScale <= 1.18f || (!window.twoPanes && window.contentWidth >= 550.dp)) {
                    Orbit(Modifier.size(if (LocalStarWindow.current.tablet) 114.dp else 88.dp))
                }
            }
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = {
                        if (!ready) dispatch("initialize")
                        else dispatch(if (running) "stop" else "start", ServiceId.ASTRBOT)
                    },
                    enabled = !manager.busy,
                    shape = MaterialTheme.shapes.medium,
                    colors = ButtonDefaults.buttonColors(containerColor = Color.White,
                        contentColor = if (running) Color(0xFFAD303C) else Color(0xFF203A97),
                        disabledContainerColor = Color(0xFFD0D8EE), disabledContentColor = Color(0xFF354971)),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    contentPadding = PaddingValues(10.dp),
                ) {
                    Icon(painterResource(if (running) R.drawable.ic_stop else R.drawable.ic_play), null, Modifier.size(18.dp))
                    Spacer(Modifier.width(7.dp))
                    Text(when {
                        manager.busy -> "处理中…"
                        !ready -> "一键准备"
                        running -> "停止 AstrBot"
                        else -> "启动 AstrBot"
                    }, textAlign = TextAlign.Center)
                }
                if (ready && service?.desiredRunning == true) {
                    Button(
                        onClick = { dispatch("restart", ServiceId.ASTRBOT) },
                        enabled = !manager.busy, modifier = Modifier.heightIn(min = 48.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0x334F74FF), contentColor = Color.White),
                        border = BorderStroke(1.dp, Color(0x99D4E1FF)), shape = MaterialTheme.shapes.medium,
                        contentPadding = PaddingValues(horizontal = 16.dp),
                    ) { Text("重启") }
                }
            }
            if (manager.versions.isNotEmpty()) {
                TextButton(onClick = { showVersions = !showVersions }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (showVersions) "收起组件版本" else "查看组件版本", color = Color.White)
                }
                if (showVersions) Text(manager.versions.entries.joinToString(" · ") { "${it.key} ${it.value}" },
                    style = MaterialTheme.typography.bodySmall, color = Color(0xFFE2EAFF))
            }
        }
    }
    storageAdvice?.let { advice ->
        RuntimeStorageDialog(advice, onContinue = {
            storageAdvice = null
            runCatching { RuntimeService.command(context, "initialize") }
                .onFailure { toast(context, it.message ?: "运行指令发送失败") }
        }, onDismiss = { storageAdvice = null })
    }
}

@Composable
private fun QqPanel(napcat: NapCatState, desktop: DesktopState,
    onTakeover: () -> Unit, onOpenQr: () -> Unit, onDetails: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val loggedIn = !napcat.onlineUin.isNullOrBlank()
    val status = when {
        loggedIn -> "已登录 · ${napcat.onlineUin}"
        napcat.running && napcat.qrScanned -> "已扫码，请在手机 QQ 确认"
        napcat.running && napcat.qrExpired -> "二维码已过期，请刷新"
        napcat.running -> "等待扫码登录"
        napcat.starting -> "${napCatStartStepLabel(napcat.startStep)} · ${rememberElapsedSeconds(true, napcat.startStartedAtMillis)} 秒"
        else -> "未登录"
    }
    var detailsOverride by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val details = detailsOverride ?: LocalStarWindow.current.tablet
    Surface(shape = MaterialTheme.shapes.large, color = colors.surfaceContainerLow, border = BorderStroke(1.dp, colors.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { detailsOverride = !details },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Image(painterResource(R.drawable.platform_qq), null, Modifier.size(36.dp))
                Column(Modifier.weight(1f)) {
                    Text("QQ 接管", style = MaterialTheme.typography.titleMedium)
                    Text(status, style = MaterialTheme.typography.bodySmall,
                        color = if (loggedIn) colors.tertiary else colors.onSurfaceVariant)
                }
                Icon(painterResource(R.drawable.ic_chevron), if (details) "收起连接详情" else "展开连接详情",
                    Modifier.size(18.dp).rotate(if (details) -90f else 90f), tint = colors.onSurfaceVariant)
            }
            if (!napcat.starting) napcat.error?.let { Text(it.take(220), color = colors.error, style = MaterialTheme.typography.bodySmall) }
            if (details) {
                HorizontalDivider(color = colors.outlineVariant)
                val installed = napcat.configuration.qqInstalled || desktop.configuration.qqInstalled
                StatusLine("Linux QQ", if (installed) "已安装" else "首次接管时下载并校验", installed)
                StatusLine("NapCat", when {
                    napcat.running -> "运行中"
                    napcat.starting -> "启动中"
                    napcat.configuration.programInstalled -> "已安装 · 已停止"
                    else -> "未安装"
                }, napcat.running)
                StatusLine("OneBot 3001", if (napcat.oneBotListening) "监听中" else "未监听", napcat.oneBotListening)
                StatusLine("AstrBot 6199", if (napcat.astrBotListening) "监听中" else "未监听", napcat.astrBotListening)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val canOpen = desktop.running || napcat.running || napcat.starting
                ManagerActionButton(if (canOpen) "打开二维码" else "扫码接管",
                    if (canOpen) onOpenQr else onTakeover, Modifier.weight(1f),
                    if (loggedIn) ActionTone.NEUTRAL else ActionTone.PRIMARY)
                ManagerActionButton("管理 QQ", onDetails, Modifier.weight(1f),
                    if (loggedIn) ActionTone.PRIMARY else ActionTone.NEUTRAL)
            }
        }
    }
}

@Composable
private fun DashboardLink(icon: Int, label: String, value: String, description: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick = onClick, color = colors.surfaceContainerLow, shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, colors.outlineVariant), modifier = Modifier.fillMaxWidth()
            .semantics { contentDescription = "$label，$value。$description" }) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(painterResource(icon), null, Modifier.size(19.dp), tint = colors.primary)
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                Icon(painterResource(R.drawable.ic_chevron), null, Modifier.size(14.dp), tint = colors.onSurfaceVariant)
            }
            Text(value, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(description, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun SystemStatusCard(
    manager: ManagerState,
    napcat: NapCatState,
    provider: ProviderSnapshot,
    persona: CompanionPersonaSnapshot,
    onDiagnostics: () -> Unit,
) {
    val astrbotRunning = manager.services[ServiceId.ASTRBOT]?.process == ProcessState.RUNNING
    val qqReady = !napcat.onlineUin.isNullOrBlank()
    val enabledModels = provider.models.count { it.enable }
    ManagerSection("系统状态", padded = false) {
        StatusLine("AstrBot", if (astrbotRunning) "运行中" else if (manager.componentsReady) "已就绪" else "待准备", astrbotRunning)
        StatusLine("QQ", if (qqReady) "已登录" else "未登录", qqReady)
        StatusLine("AI 模型", if (enabledModels > 0) "已启用 $enabledModels 个" else "未启用", enabledModels > 0)
        StatusLine("默认人格", persona.defaultId ?: "可爱", persona.dbReady)
        ManagerActionButton("打开环境诊断", onDiagnostics, Modifier.fillMaxWidth(), ActionTone.NEUTRAL,
            description = "打开环境诊断，检查运行环境和组件状态")
    }
}

@Composable
private fun QuickStartCard(
    manager: ManagerState,
    napcat: NapCatState,
    provider: ProviderSnapshot,
    persona: CompanionPersonaSnapshot,
    onNavigate: (CompanionScreen) -> Unit,
) {
    val modelReady = aiHomeConnectivitySummary(provider).enabledCount > 0
    val qqReady = !napcat.onlineUin.isNullOrBlank()
    val steps = listOf(
        Triple("准备运行环境", manager.environmentInstalled && manager.componentsReady, CompanionScreen.SETTINGS),
        Triple("配置 AI 模型", modelReady, CompanionScreen.AI),
        Triple("选择默认人格", persona.dbReady && !persona.defaultId.isNullOrBlank(), CompanionScreen.PERSONA),
        Triple("登录 QQ", qqReady, CompanionScreen.QQ),
    )
    val done = steps.count { it.second }
    ManagerSection("快速开始") {
        Text("已完成 $done/${steps.size} 项，点击未完成项目即可继续设置。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        steps.forEachIndexed { index, (label, complete, destination) ->
            Surface(
                onClick = { if (!complete) onNavigate(destination) },
                enabled = !complete,
                color = if (complete) MaterialTheme.colorScheme.tertiary.copy(alpha = .08f)
                else MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth().semantics {
                    contentDescription = "$label，${if (complete) "已完成" else "待设置"}"
                },
            ) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.size(24.dp).background(
                        if (complete) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.outline,
                        CircleShape), contentAlignment = Alignment.Center) {
                        Text(if (complete) "✓" else "${index + 1}",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (complete) MaterialTheme.colorScheme.onTertiary else MaterialTheme.colorScheme.surface)
                    }
                    Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Text(if (complete) "已完成" else "去设置",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (complete) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

@Composable
internal fun HomeScreen(
    layout: CompanionWidthClass, manager: ManagerState, napcat: NapCatState, desktop: DesktopState,
    provider: ProviderSnapshot, persona: CompanionPersonaSnapshot, onNavigate: (CompanionScreen) -> Unit,
    onTakeover: () -> Unit, onOpenQr: () -> Unit,
) {
    val context = LocalContext.current
    var notifications by remember { mutableStateOf(permissionNotifications(context)) }
    var exempt by remember { mutableStateOf(permissionBatteryExempt(context)) }
    LifecycleResumeEffect(context) {
        notifications = permissionNotifications(context)
        exempt = permissionBatteryExempt(context)
        onPauseOrDispose { }
    }
    val wide = layout == CompanionWidthClass.EXPANDED
    val gap = Arrangement.spacedBy(14.dp)
    val controls: @Composable () -> Unit = {
        RuntimePanel(manager)
        manager.error?.let { ManagerNotice("运行错误", it.take(220), true) { onNavigate(CompanionScreen.SETTINGS) } }
        QqPanel(napcat, desktop, onTakeover, onOpenQr) { onNavigate(CompanionScreen.QQ) }
        SystemStatusCard(manager, napcat, provider, persona) { onNavigate(CompanionScreen.SETTINGS) }
    }
    val shortcuts: @Composable () -> Unit = {
        val summary = aiHomeConnectivitySummary(provider)
        QuickStartCard(manager, napcat, provider, persona, onNavigate)
        val ai: @Composable () -> Unit = {
            DashboardLink(R.drawable.ic_ai, "AI 模型", if (summary.enabledCount == 0) "未启用" else "已启用 ${summary.enabledCount} 个", when {
                summary.failedCount > 0 -> "${summary.failedCount} 个连接失败"
                summary.enabledCount == 0 -> "添加或启用模型"
                else -> "${summary.successCount} 个连接成功"
            }) { onNavigate(CompanionScreen.AI) }
        }
        val characters: @Composable () -> Unit = {
            DashboardLink(R.drawable.ic_persona, "默认人格", persona.defaultId ?: "可爱",
                if (persona.dbReady) "选择或编辑人格" else "启动后可编辑"
            ) { onNavigate(CompanionScreen.PERSONA) }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth < 290.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)) {
                Column(verticalArrangement = gap) { ai(); characters() }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.weight(1f)) { ai() }
                    Box(Modifier.weight(1f)) { characters() }
                }
            }
        }
        if (LocalStarWindow.current.tablet) {
            val sessions: @Composable () -> Unit = {
                ManagerSection("会话管理", padded = false) {
                    ManagerSettingsRow("好友私聊", R.drawable.ic_chat_private, "回复开关、模型与记忆") {
                        onNavigate(CompanionScreen.CHAT_SETTINGS_PRIVATE)
                    }
                    ManagerSettingsRow("群聊", R.drawable.ic_tasks, "智能参与、频率与冷却", divider = false) {
                        onNavigate(CompanionScreen.CHAT_SETTINGS_GROUP)
                    }
                }
            }
            val background: @Composable () -> Unit = {
                ManagerSection("后台运行") {
                    StatusLine("消息通知", if (notifications) "已授权" else "未授权", notifications)
                    StatusLine("电池优化", if (exempt) "已忽略" else "未忽略", exempt)
                    ManagerActionButton("管理后台权限", { onNavigate(CompanionScreen.PERMISSIONS) },
                        Modifier.fillMaxWidth(), ActionTone.NEUTRAL)
                }
            }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                if (maxWidth >= 560.dp && LocalDensity.current.fontScale <= 1.25f) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box(Modifier.weight(1f)) { sessions() }
                        Box(Modifier.weight(1f)) { background() }
                    }
                } else {
                    Column(verticalArrangement = gap) { sessions(); background() }
                }
            }
        } else Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
            Column {
                ManagerSettingsRow("会话设置", R.drawable.ic_chat_private, "管理好友私聊与群聊回复") {
                    onNavigate(CompanionScreen.CHAT_SETTINGS_PRIVATE)
                }
                ManagerSettingsRow("后台运行", R.drawable.ic_notification, when {
                    !notifications && !exempt -> "通知与电池权限待设置"
                    !notifications -> "通知权限待设置"
                    !exempt -> "电池优化待设置"
                    else -> "通知与电池权限已就绪"
                }, divider = false) { onNavigate(CompanionScreen.PERMISSIONS) }
            }
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
        .padding(horizontal = if (wide) 24.dp else 16.dp).padding(top = 6.dp, bottom = 24.dp), verticalArrangement = gap) {
        if (wide) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(1.04f), verticalArrangement = gap) { controls() }
                Column(Modifier.weight(.96f), verticalArrangement = gap) { shortcuts() }
            }
        } else {
            controls()
            shortcuts()
        }
    }
}
