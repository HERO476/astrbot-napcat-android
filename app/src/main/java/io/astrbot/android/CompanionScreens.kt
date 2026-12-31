package io.astrbot.android

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.astrbot.android.core.ApkUpdateUiPolicy
import io.astrbot.android.core.PermissionFallbackPolicy
import io.astrbot.android.core.UpdateEntryAction
import io.astrbot.android.core.UpdateEntryPolicy
import io.astrbot.android.core.UpdateMultiSourcePolicy
import io.astrbot.android.core.ProcessState
import io.astrbot.android.core.UpdateDownloadBackgroundPolicy
import io.astrbot.android.core.ServiceId
import io.astrbot.android.runtime.*
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

internal fun permissionNotifications(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= 33) {
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
    } else {
        runCatching { context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() != false }
            .getOrDefault(false)
    }
}

internal fun permissionBatteryExempt(context: Context): Boolean = runCatching {
    context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
}.getOrDefault(false)

internal fun permissionUnknownSources(context: Context): Boolean = runCatching {
    context.packageManager.canRequestPackageInstalls()
}.getOrDefault(false)

internal fun toast(context: Context, message: String) {
    runCatching { Toast.makeText(context, message.take(180), Toast.LENGTH_SHORT).show() }
}

@Composable
internal fun TouchTextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    androidx.compose.material3.TextButton(
        onClick = onClick,
        modifier = modifier.sizeIn(minWidth = CompanionMinTouchTarget, minHeight = CompanionMinTouchTarget),
        enabled = enabled,
        content = content,
    )
}

// ---------------------------------------------------------------- AI

@Composable
internal fun AiScreen(
    context: Context,
    repo: CompanionProviderRepository,
    snapshot: ProviderSnapshot,
    layout: CompanionWidthClass,
    onMessage: (String) -> Unit,
) {
    val expanded = layout == CompanionWidthClass.EXPANDED
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    val listScroll = rememberScrollState()
    val modelPane = rememberSaveableStateHolder()
    var selectedModelId by rememberSaveable { mutableStateOf<String?>(null) }
    var editingModelId by rememberSaveable { mutableStateOf<String?>(null) }
    var deletingModelId by rememberSaveable { mutableStateOf<String?>(null) }
    var showAddModelFlow by rememberSaveable { mutableStateOf(false) }
    var editingKeySourceId by rememberSaveable { mutableStateOf<String?>(null) }
    var addingSource by rememberSaveable { mutableStateOf(false) }
    val autoProgress by repo.autoTestProgress.collectAsStateWithLifecycle()
    val groups = remember(snapshot) { visibleAiGroups(snapshot) }
    val visibleModels = remember(snapshot) { groups.flatMap { it.models } }
    val catalogProviders = remember(snapshot) { repo.catalogProviders() }
    LaunchedEffect(expanded, visibleModels) {
        if (expanded && visibleModels.isNotEmpty() && visibleModels.none { it.id == selectedModelId }) {
            selectedModelId = (visibleModels.firstOrNull { it.enable } ?: visibleModels.firstOrNull())?.id
        }
    }

    LaunchedEffect(Unit) {
        // Background auto-testing is app-level; the page only refreshes/display persisted results.
        runCatching { repo.refresh() }
    }

    val sourceList: @Composable () -> Unit = {
        if (groups.isEmpty()) {
            ManagerSection("添加第一个模型") {
                ManagerGlyph(R.drawable.ic_ai)
                Text(
                    "选择提供商，填写 API Key，启用模型后即可测试。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ManagerActionButton(
                    "添加模型",
                    { showAddModelFlow = true },
                    Modifier.fillMaxWidth(),
                    ActionTone.PRIMARY,
                    enabled = !busy,
                )
            }
        } else {
            groups.forEach { group ->
                val source = group.source
                ManagerSection("${source.provider.ifBlank { source.id }}（${group.models.size} 个模型）") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(source.provider.ifBlank { source.id }, style = MaterialTheme.typography.titleMedium)
                            Text("${source.id} · ${providerTypeLabel(source.type)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = if (group.keyConfigured) MaterialTheme.colorScheme.tertiary.copy(alpha = .12f) else MaterialTheme.colorScheme.errorContainer,
                        ) {
                            Text(
                                if (group.keyConfigured) "Key 已配置" else "Key 未配置",
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (group.keyConfigured) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "API Key：${if (group.keyConfigured) repo.maskedKey(source.id) else "未配置"}",
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        TouchTextButton(onClick = { editingKeySourceId = source.id }, enabled = !busy) {
                            Text(if (group.keyConfigured) "更新 Key" else "设置 Key")
                        }
                    }
                    Text(
                        "${source.apiBase} · 超时 ${source.timeout}s" +
                            (source.proxy.takeIf { it.isNotBlank() }?.let { " · 代理 $it" } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    group.models.forEach { model ->
                        val selected = expanded && selectedModelId == model.id
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.fillMaxWidth().then(
                                if (expanded) Modifier.clickable(enabled = !busy) { selectedModelId = model.id } else Modifier,
                            ),
                        ) {
                            Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(model.model.ifBlank { model.id }, style = MaterialTheme.typography.titleSmall)
                                        val visionLabel = modelVisionCapability(model).label
                                        Text(
                                            "${model.id} · ${if (model.enable) "已启用" else "已停用"} · $visionLabel",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (model.enable) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Switch(
                                        checked = model.enable,
                                        enabled = !busy,
                                        onCheckedChange = { next ->
                                            scope.launch {
                                                busy = true
                                                val result = repo.saveModelEdit(source.id, model.id, model.model, source.apiBase,
                                                    source.timeout, source.proxy, next, null)
                                                result.onFailure { onMessage(it.message ?: "保存失败") }
                                                result.onSuccess { onMessage(if (next) "已启用 ${model.model}" else "已停用 ${model.model}") }
                                                busy = false
                                            }
                                        },
                                    )
                                }
                                val testResult = snapshot.testResults[model.id]
                                if (testResult != null) {
                                    Text(
                                        aiTestResultText(testResult),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (testResult.ok) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error,
                                    )
                                } else {
                                    val testingNow = autoProgress.running && autoProgress.currentModelId == model.id
                                    Text(
                                        if (testingNow) "正在测试…" else "尚未测试",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (testingNow) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    TouchTextButton(
                                        onClick = {
                                            if (expanded) selectedModelId = model.id else {
                                                modelPane.removeState(model.id)
                                                editingModelId = model.id
                                            }
                                        },
                                        enabled = !busy,
                                    ) { Text("编辑") }
                                    TouchTextButton(onClick = {
                                        scope.launch {
                                            busy = true
                                            val result = repo.testConnection(model.id)
                                            onMessage(result.message)
                                            busy = false
                                        }
                                    }, enabled = !busy) { Text("连通测试") }
                                    TouchTextButton(
                                        onClick = { deletingModelId = model.id },
                                        enabled = !busy,
                                    ) { Text("删除", color = MaterialTheme.colorScheme.error) }
                                }
                            }
                        }
                    }
                }
            }
        }
        var help by rememberSaveable { mutableStateOf(false) }
        TextButton(onClick = { help = !help }, modifier = Modifier.heightIn(min = 48.dp)) {
            Icon(painterResource(R.drawable.ic_info), null, Modifier.size(17.dp))
            Spacer(Modifier.width(6.dp))
            Text(if (help) "收起图片能力说明" else "模型如何处理图片？")
        }
        if (help) Text(
            "私聊、群聊 @ 机器人和群聊单发图片都会交给模型处理，群聊纯 mface 表情除外。可在编辑模型时声明图片能力。未声明时沿用 AstrBot 默认设置，明确不支持时会回复提示。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    if (expanded) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(
                Modifier.weight(0.43f).fillMaxHeight().verticalScroll(listScroll),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (!snapshot.configReady) {
                    ManagerNotice("配置未生成", "首次启动 AstrBot 后生成配置。现在可先保存 API Key。", false)
                }
                snapshot.error?.let { ManagerNotice("AI 配置错误", it.take(200), true) }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    ManagerActionButton("刷新", { scope.launch { runCatching { repo.refresh() } } }, Modifier.weight(1f), ActionTone.NEUTRAL, enabled = !busy)
                    if (groups.isNotEmpty()) {
                        ManagerActionButton("添加模型", { showAddModelFlow = true }, Modifier.weight(1f), ActionTone.PRIMARY, enabled = !busy)
                    }
                }
                if (visibleModels.isNotEmpty()) AiAutoTestControls(
                    progress = autoProgress,
                    enabled = !busy && !autoProgress.running && visibleModels.isNotEmpty(),
                    onRunManual = {
                        scope.launch {
                            busy = true
                            try {
                                repo.runManualAutoTest()
                            } finally {
                                busy = false
                            }
                        }
                    },
                )
                sourceList()
            }
            Column(
                Modifier.weight(0.58f).fillMaxHeight().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val selected = visibleModels.firstOrNull { it.id == selectedModelId }
                val selectedSource = selected?.let { model -> snapshot.sources.firstOrNull { it.id == model.sourceId } }
                if (selected == null || selectedSource == null) {
                    ManagerSection(if (visibleModels.isEmpty()) "接入步骤" else "模型详情") {
                        if (snapshot.error != null) {
                            Text("配置加载失败：${snapshot.error}", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error)
                        } else if (visibleModels.isEmpty()) {
                            StatusLine("第一步", "选择模型提供商")
                            StatusLine("第二步", "选择或输入模型名称")
                            StatusLine("第三步", "填写密钥并启用模型")
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            Text("启用后自动测试连接。测试结果会显示在模型名称下方。",
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            Text("从左侧列表选择模型后，可在此编辑模型 ID、Base URL、超时、代理与 API Key，并进行启停、保存、连通测试或删除。",
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                } else {
                    modelPane.SaveableStateProvider(selected.id) {
                        ExpandedAiEditor(
                            source = selectedSource, model = selected, testResult = snapshot.testResults[selected.id],
                            repo = repo, busy = busy, onBusyChange = { busy = it }, onMessage = onMessage,
                            onDeleted = {
                                selectedModelId = null
                                if (editingModelId == selected.id) editingModelId = null
                            },
                        )
                    }
                }
            }
        }
    } else {
        Column(
            Modifier.fillMaxSize().verticalScroll(listScroll).padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!snapshot.configReady) {
                ManagerNotice("配置未生成", "首次启动 AstrBot 后生成配置。现在可先保存 API Key。", false)
            }
            snapshot.error?.let { ManagerNotice("AI 配置错误", it.take(200), true) }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                ManagerActionButton("刷新", { scope.launch { runCatching { repo.refresh() } } }, Modifier.weight(1f), ActionTone.NEUTRAL, enabled = !busy)
                if (groups.isNotEmpty()) {
                    ManagerActionButton("添加模型", { showAddModelFlow = true }, Modifier.weight(1f), ActionTone.PRIMARY, enabled = !busy)
                }
            }
            if (visibleModels.isNotEmpty()) AiAutoTestControls(
                progress = autoProgress,
                enabled = !busy && !autoProgress.running && visibleModels.isNotEmpty(),
                onRunManual = {
                    scope.launch {
                        busy = true
                        try {
                            repo.runManualAutoTest()
                        } finally {
                            busy = false
                        }
                    }
                },
            )
            sourceList()
        }
    }

    if (editingModelId != null) {
        val editingModel = visibleModels.firstOrNull { it.id == editingModelId }
        val editingSource = editingModel?.let { m -> snapshot.sources.firstOrNull { it.id == m.sourceId } }
        if (editingModel != null && editingSource != null) {
            ModelEditDialog(
                source = editingSource, model = editingModel, repo = repo,
                onDismiss = { editingModelId = null },
                onDone = { message -> editingModelId = null; onMessage(message) },
            )
        }
    }
    val deletingModel = snapshot.models.firstOrNull { it.id == deletingModelId }
    if (deletingModel != null) {
        AlertDialog(
            modifier = Modifier.widthIn(max = CompanionDialogMaxWidth),
            onDismissRequest = { if (!busy) deletingModelId = null },
            title = { Text("删除模型") },
            text = { Text("确定删除模型「${deletingModel.id}」？预置模型删除后不会自动恢复。") },
            confirmButton = {
                TouchTextButton(enabled = !busy, onClick = {
                    deletingModelId = null
                    scope.launch {
                        busy = true
                        val result = repo.deleteModel(deletingModel.id)
                        if (result.writeCommitted) {
                            if (selectedModelId == deletingModel.id) selectedModelId = null
                            if (editingModelId == deletingModel.id) editingModelId = null
                        }
                        onMessage(result.fold({ "已删除模型 ${deletingModel.id}" }, { it.message ?: "删除失败" }))
                        busy = false
                    }
                }) { Text("删除") }
            },
            dismissButton = { TouchTextButton(onClick = { deletingModelId = null }, enabled = !busy) { Text("取消") } },
        )
    }
    if (showAddModelFlow) {
        AddModelFlowDialog(
            repo = repo,
            snapshot = snapshot,
            catalogProviders = catalogProviders,
            onDismiss = { showAddModelFlow = false },
            onDone = { message ->
                showAddModelFlow = false
                onMessage(message)
            },
            onMessage = onMessage,
            onOpenCustomProvider = { addingSource = true },
            onOpenKey = { sourceId -> editingKeySourceId = sourceId },
        )
    }
    val keySource = snapshot.sources.firstOrNull { it.id == editingKeySourceId }
        ?: catalogProviders.firstOrNull { it.id == editingKeySourceId }?.let { entry ->
            ProviderSourceItem(
                id = entry.id,
                provider = entry.provider,
                type = entry.type,
                apiBase = entry.apiBase,
                timeout = 120,
                proxy = "",
                preset = entry.preset,
                extra = JSONObject(),
            )
        }
    if (keySource != null) {
        KeyDialog(keySource, repo, onDismiss = { editingKeySourceId = null }, onDone = { msg -> editingKeySourceId = null; onMessage(msg) })
    }
    if (addingSource) {
        AddSourceDialog(repo, onDismiss = { addingSource = false }, onDone = { msg -> addingSource = false; onMessage(msg) })
    }
}

private fun aiTestResultText(result: ProviderTestResult): String =
    (if (result.ok) "✓ " else "✗ ") + result.message +
        (result.latencyMs?.let { "（${it} ms）" } ?: "")

@Composable
private fun AiAutoTestControls(
    progress: AiModelAutoTestProgress,
    enabled: Boolean,
    onRunManual: () -> Unit,
) {
    ManagerSection("连通测试") {
        Text("启用模型后自动测试连接。配置或密钥变更后会重新测试。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        ManagerActionButton("重新测试", onRunManual, Modifier.fillMaxWidth(), ActionTone.NEUTRAL, enabled = enabled)
        if (progress.running) {
            val total = progress.total.coerceAtLeast(0)
            val fraction = if (total > 0) progress.completed.toFloat() / total else 0f
            LinearProgressIndicator(progress = { fraction.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
            Text(
                "正在${if (progress.mode == AiModelAutoTestMode.MANUAL) "手动" else "自动"}测试 " +
                    "${progress.completed + 1}/$total：${progress.currentLabel.orEmpty()}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        } else if (progress.total > 0 && !progress.lastMessage.isNullOrBlank()) {
            Text(progress.lastMessage, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ExpandedAiEditor(
    source: ProviderSourceItem,
    model: ProviderModelItem,
    testResult: ProviderTestResult?,
    repo: CompanionProviderRepository,
    busy: Boolean,
    onBusyChange: (Boolean) -> Unit,
    onMessage: (String) -> Unit,
    onDeleted: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var modelId by rememberSaveable(model.id) { mutableStateOf(model.model) }
    var apiBase by rememberSaveable(model.id) { mutableStateOf(source.apiBase) }
    var timeout by rememberSaveable(model.id) { mutableStateOf(source.timeout.toString()) }
    var proxy by rememberSaveable(model.id) { mutableStateOf(source.proxy) }
    var key by remember(model.id) { mutableStateOf("") }
    var enabled by rememberSaveable(model.id) { mutableStateOf(model.enable) }
    val initialVisionCapability = modelVisionCapability(model)
    var supportsImage by rememberSaveable(model.id) { mutableStateOf(initialVisionCapability == ModelVisionCapability.SUPPORTED) }
    var visionTouched by rememberSaveable(model.id) { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    ManagerSection("模型详情 · ${model.id}") {
        Text("${source.provider} / ${source.id}", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(modelId, { modelId = it }, label = { Text("模型 ID") }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), enabled = !busy)
        OutlinedTextField(apiBase, { apiBase = it }, label = { Text("Base URL（https://）") }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), enabled = !busy)
        OutlinedTextField(timeout, { timeout = it }, label = { Text("超时（秒）") }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), enabled = !busy,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        OutlinedTextField(proxy, { proxy = it }, label = { Text("代理（可选）") }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), enabled = !busy)
        OutlinedTextField(key, { key = it }, label = { Text("API Key（留空保持现有密钥）") }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), enabled = !busy,
            visualTransformation = PasswordVisualTransformation())
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("启用该模型", Modifier.weight(1f))
            Switch(checked = enabled, onCheckedChange = { enabled = it }, enabled = !busy)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("支持图片（视觉/多模态）", Modifier.weight(1f))
            Switch(
                checked = supportsImage,
                onCheckedChange = { supportsImage = it; visionTouched = true },
                enabled = !busy,
            )
        }
        val shownCapability = when {
            !visionTouched && initialVisionCapability == ModelVisionCapability.UNDECLARED -> "未声明（AstrBot 默认不过滤图片）"
            supportsImage -> "支持图片（多模态）"
            else -> "不支持图片（纯文本）"
        }
        StatusLine("图片能力", shownCapability, supportsImage)
        if (!visionTouched && initialVisionCapability == ModelVisionCapability.UNDECLARED) {
            TouchTextButton(enabled = !busy, onClick = { supportsImage = false; visionTouched = true }) {
                Text("明确设为不支持图片（写入 modalities）")
            }
        }
        Text("开启后保存会写入 modalities = [text, image, tool_use]；关闭/明确不支持会写入 [text, tool_use]；未声明时不改动原配置。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        StatusLine("当前密钥", repo.maskedKey(source.id), true)
        Text("保存时若 AstrBot 正在运行会先停止，写入读回后自动重启。", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (testResult != null) {
            Text((if (testResult.ok) "✓ " else "✗ ") + testResult.message +
                (testResult.latencyMs?.let { "（${it} ms）" } ?: ""),
                style = MaterialTheme.typography.bodySmall,
                color = if (testResult.ok) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error)
        } else {
            Text("尚未测试", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        ManagerActionButton("保存模型", {
            val timeoutValue = timeout.trim().toIntOrNull()
            if (timeoutValue == null) {
                onMessage("超时必须为数字")
            } else {
                scope.launch {
                    onBusyChange(true)
                    val visionOverride: Boolean? = if (visionTouched || initialVisionCapability != ModelVisionCapability.UNDECLARED) supportsImage else null
                    val result = repo.saveModelEdit(source.id, model.id, modelId, apiBase, timeoutValue, proxy, enabled, key.takeIf { it.isNotBlank() }, supportsImage = visionOverride)
                    onBusyChange(false)
                    if (result.writeCommitted) key = ""
                    onMessage(result.fold({ "已保存 ${model.id}" }, { it.message ?: "保存失败" }))
                }
            }
        }, Modifier.fillMaxWidth(), ActionTone.PRIMARY, enabled = !busy)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            ManagerActionButton("连通测试", {
                scope.launch {
                    onBusyChange(true)
                    val result = repo.testConnection(model.id)
                    onMessage(result.message)
                    onBusyChange(false)
                }
            }, Modifier.weight(1f), ActionTone.NEUTRAL, enabled = !busy)
            ManagerActionButton("删除模型", { confirmDelete = true }, Modifier.weight(1f), ActionTone.STOP, enabled = !busy)
        }
    }
    if (confirmDelete) {
        AlertDialog(
            modifier = Modifier.widthIn(max = CompanionDialogMaxWidth),
            onDismissRequest = { if (!busy) confirmDelete = false },
            title = { Text("删除模型") },
            text = { Text("确定删除模型「${model.id}」？预置模型删除后不会自动恢复。") },
            confirmButton = {
                TouchTextButton(enabled = !busy, onClick = {
                    confirmDelete = false
                    scope.launch {
                        onBusyChange(true)
                        val result = repo.deleteModel(model.id)
                        if (result.writeCommitted) onDeleted()
                        onMessage(result.fold({ "已删除模型 ${model.id}" }, { it.message ?: "删除失败" }))
                        onBusyChange(false)
                    }
                }) { Text("删除") }
            },
            dismissButton = { TouchTextButton(onClick = { confirmDelete = false }, enabled = !busy) { Text("取消") } },
        )
    }
}

@Composable
private fun ModelEditDialog(
    source: ProviderSourceItem,
    model: ProviderModelItem,
    repo: CompanionProviderRepository,
    onDismiss: () -> Unit,
    onDone: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var modelId by rememberSaveable(model.id) { mutableStateOf(model.model) }
    var apiBase by rememberSaveable(model.id) { mutableStateOf(source.apiBase) }
    var timeout by rememberSaveable(model.id) { mutableStateOf(source.timeout.toString()) }
    var proxy by rememberSaveable(model.id) { mutableStateOf(source.proxy) }
    var key by rememberSaveable(model.id) { mutableStateOf("") }
    var enabled by rememberSaveable(model.id) { mutableStateOf(model.enable) }
    val initialVisionCapability = modelVisionCapability(model)
    var supportsImage by rememberSaveable(model.id) { mutableStateOf(initialVisionCapability == ModelVisionCapability.SUPPORTED) }
    var visionTouched by rememberSaveable(model.id) { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    AlertDialog(
        modifier = Modifier.widthIn(max = CompanionDialogMaxWidth),
        onDismissRequest = { if (!working) onDismiss() },
        title = { Text("编辑模型") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(model.id, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(modelId, { modelId = it }, label = { Text("模型 ID") }, singleLine = true)
                OutlinedTextField(apiBase, { apiBase = it }, label = { Text("Base URL（https://）") }, singleLine = true)
                OutlinedTextField(timeout, { timeout = it }, label = { Text("超时（秒）") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                OutlinedTextField(proxy, { proxy = it }, label = { Text("代理（可选）") }, singleLine = true)
                OutlinedTextField(key, { key = it }, label = { Text("API Key（留空保持现有密钥）") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("启用该模型", Modifier.weight(1f))
                    Switch(checked = enabled, onCheckedChange = { enabled = it }, enabled = !working)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("支持图片（视觉/多模态）", Modifier.weight(1f))
                    Switch(
                        checked = supportsImage,
                        onCheckedChange = { supportsImage = it; visionTouched = true },
                        enabled = !working,
                    )
                }
                val shownCapability = when {
                    !visionTouched && initialVisionCapability == ModelVisionCapability.UNDECLARED -> "未声明（旧配置缺 modalities，按 AstrBot 默认不过滤图片）"
                    supportsImage -> "支持图片（写入 modalities 含 image）"
                    else -> "不支持图片（写入 modalities = [text, tool_use]）"
                }
                Text("当前图片能力：$shownCapability",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (!visionTouched && initialVisionCapability == ModelVisionCapability.UNDECLARED) {
                    TouchTextButton(enabled = !working, onClick = { supportsImage = false; visionTouched = true }) {
                        Text("明确设为不支持图片（写入 modalities）")
                    }
                }
                Text("当前密钥：${repo.maskedKey(source.id)}；保存时若 AstrBot 正在运行会先停止，写入读回后自动重启。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TouchTextButton(enabled = !working, onClick = {
                val timeoutValue = timeout.trim().toIntOrNull()
                    ?: run { onDone("超时必须为数字"); return@TouchTextButton }
                scope.launch {
                    working = true
                    val visionOverride: Boolean? = if (visionTouched || initialVisionCapability != ModelVisionCapability.UNDECLARED) supportsImage else null
                    val result = repo.saveModelEdit(source.id, model.id, modelId, apiBase, timeoutValue, proxy, enabled, key.takeIf { it.isNotBlank() }, supportsImage = visionOverride)
                    working = false
                    result.onSuccess { onDone("已保存 ${model.id}") }
                        .onFailure { onDone(it.message ?: "保存失败") }
                }
            }) { Text(if (working) "保存中…" else "保存") }
        },
        dismissButton = { TouchTextButton(onClick = onDismiss, enabled = !working) { Text("取消") } },
    )
}

@Composable
private fun AddModelFlowDialog(
    repo: CompanionProviderRepository,
    snapshot: ProviderSnapshot,
    catalogProviders: List<ProviderCatalogEntry>,
    onDismiss: () -> Unit,
    onDone: (String) -> Unit,
    onMessage: (String) -> Unit,
    onOpenCustomProvider: () -> Unit,
    onOpenKey: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var selectedProviderId by rememberSaveable { mutableStateOf<String?>(null) }
    var providerQuery by rememberSaveable { mutableStateOf("") }
    var modelQuery by rememberSaveable { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val provider = catalogProviders.firstOrNull { it.id == selectedProviderId }
    if (provider == null) {
        val filtered = filterProviderCatalog(catalogProviders, providerQuery)
        AlertDialog(
            modifier = Modifier.widthIn(max = CompanionDialogMaxWidth),
            onDismissRequest = { if (!working) onDismiss() },
            title = { Text("添加模型 · 选择提供商") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        providerQuery, { providerQuery = it },
                        label = { Text("搜索提供商") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(), enabled = !working,
                    )
                    Text("选择提供商后，再选择或输入模型。主页面只展示已添加/已配置的模型。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (filtered.isEmpty()) {
                        Text("未找到匹配的提供商", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                    }
                    Column(
                        Modifier.fillMaxWidth().heightIn(max = 340.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        filtered.forEach { entry ->
                            val keyConfigured = entry.id in snapshot.keyConfigured
                            Surface(
                                shape = MaterialTheme.shapes.medium,
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                modifier = Modifier.fillMaxWidth().clickable(enabled = !working) {
                                    selectedProviderId = entry.id
                                    modelQuery = ""
                                    error = null
                                },
                            ) {
                                Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(entry.provider, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                                        Text(
                                            if (keyConfigured) "Key 已配置" else "Key 未配置",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (keyConfigured) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Text("${entry.id} · ${providerTypeLabel(entry.type)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    if (entry.models.isNotEmpty()) {
                                        Text("可选模型 ${entry.models.size} 个",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }
                    TouchTextButton(onClick = onOpenCustomProvider, enabled = !working) { Text("自定义提供商…") }
                }
            },
            confirmButton = { TouchTextButton(onClick = onDismiss, enabled = !working) { Text("取消") } },
        )
    } else {
        val visible = visibleAiModels(snapshot)
        val choices = catalogModelChoices(provider, snapshot, visible)
        val filtered = filterModelChoices(choices, modelQuery)
        val keyConfigured = provider.id in snapshot.keyConfigured
        val query = modelQuery.trim()
        val customCandidate = query.takeIf { candidate ->
            candidate.isNotEmpty() && choices.none { it.equals(candidate, ignoreCase = true) }
        }
        fun addModel(modelName: String) {
            if (working) return
            scope.launch {
                working = true
                error = null
                val enable = repo.keyFor(provider.id) != null
                val result = repo.ensureModelAdded(provider.id, modelName, enable = enable)
                working = false
                result.onSuccess {
                    val name = modelName.trim()
                    onDone(
                        if (enable) "已添加并启用模型 $name，已加入自动测试队列"
                        else "已添加模型 $name（当前未配置 Key，暂未启用；配置 Key 后启用会自动测试）",
                    )
                }.onFailure {
                    if (it is SavedRestartFailure) {
                        onDone(it.message.orEmpty())
                    } else {
                        error = it.message ?: "添加失败"
                        onMessage(error ?: "添加失败")
                    }
                }
            }
        }
        AlertDialog(
            modifier = Modifier.widthIn(max = CompanionDialogMaxWidth),
            onDismissRequest = { if (!working) onDismiss() },
            title = { Text("添加模型 · ${provider.provider}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TouchTextButton(onClick = {
                        selectedProviderId = null
                        modelQuery = ""
                        error = null
                    }, enabled = !working) { Text("← 返回提供商") }
                    Text("${provider.id} · ${providerTypeLabel(provider.type)} · ${provider.apiBase}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (keyConfigured) "Key 已配置" else "Key 未配置（新模型会先保存为停用）",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (keyConfigured) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f),
                        )
                        if (!keyConfigured) {
                            TouchTextButton(onClick = { onOpenKey(provider.id) }, enabled = !working) { Text("设置 Key") }
                        }
                    }
                    Text("新添加的模型会明确写入 modalities=[text, tool_use]（不支持图片）；添加后可在「编辑模型」里开启「支持图片」并保存。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(
                        modelQuery, { modelQuery = it },
                        label = { Text("搜索模型或输入自定义模型 ID") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(), enabled = !working,
                    )
                    if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
                    error?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    if (filtered.isEmpty()) {
                        Text(
                            if (choices.isEmpty()) "该提供商暂无更多可选模型，可直接输入自定义模型 ID。"
                            else "未找到匹配的模型",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Column(
                        Modifier.fillMaxWidth().heightIn(max = 280.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        filtered.forEach { name ->
                            Surface(
                                shape = MaterialTheme.shapes.medium,
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                modifier = Modifier.fillMaxWidth().clickable(enabled = !working) { addModel(name) },
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                                    Text("添加", style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                    }
                    if (customCandidate != null) {
                        ManagerActionButton(
                            "添加自定义模型：$customCandidate",
                            { addModel(customCandidate) },
                            Modifier.fillMaxWidth(),
                            ActionTone.NEUTRAL,
                            enabled = !working,
                        )
                    }
                }
            },
            confirmButton = { TouchTextButton(onClick = onDismiss, enabled = !working) { Text("关闭") } },
        )
    }
}

@Composable
private fun KeyDialog(source: ProviderSourceItem, repo: CompanionProviderRepository, onDismiss: () -> Unit, onDone: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var key by rememberSaveable(source.id) { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    AlertDialog(
        modifier = Modifier.widthIn(max = CompanionDialogMaxWidth),
        onDismissRequest = { if (!working) onDismiss() },
        title = { Text("设置 API Key · ${source.id}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Key 使用 Android Keystore AES-GCM 加密保存，不写入日志；仅在应用写入 AstrBot 配置时使用。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(key, { key = it }, label = { Text("API Key") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation())
                Row {
                    TouchTextButton(onClick = {
                        scope.launch {
                            working = true
                            repo.saveKeyAndApply(source.id, key)
                                .onSuccess { onDone("密钥已加密保存") }
                                .onFailure { onDone(it.message ?: "保存失败") }
                            working = false
                        }
                    }, enabled = !working && key.isNotBlank()) { Text("保存") }
                    TouchTextButton(onClick = {
                        scope.launch {
                            working = true
                            repo.removeKey(source.id)
                                .onSuccess { onDone("已清除密钥") }
                                .onFailure { onDone(it.message ?: "清除失败") }
                            working = false
                        }
                    }, enabled = !working) { Text("清除密钥", color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        confirmButton = { TouchTextButton(onClick = onDismiss, enabled = !working) { Text("关闭") } },
    )
}

@Composable
private fun AddSourceDialog(repo: CompanionProviderRepository, onDismiss: () -> Unit, onDone: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var id by rememberSaveable { mutableStateOf("") }
    var apiBase by rememberSaveable { mutableStateOf("") }
    var type by rememberSaveable { mutableStateOf("openai_chat_completion") }
    var working by remember { mutableStateOf(false) }
    AlertDialog(
        modifier = Modifier.widthIn(max = CompanionDialogMaxWidth),
        onDismissRequest = { if (!working) onDismiss() },
        title = { Text("添加自定义来源") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(id, { id = it }, label = { Text("来源 ID") }, singleLine = true)
                OutlinedTextField(apiBase, { apiBase = it }, label = { Text("Base URL（https://）") }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = type == "openai_chat_completion", onClick = { type = "openai_chat_completion" }, label = { Text("OpenAI 兼容") }, modifier = Modifier.heightIn(min = CompanionMinTouchTarget))
                    FilterChip(selected = type == "anthropic_chat_completion", onClick = { type = "anthropic_chat_completion" }, label = { Text("Anthropic") }, modifier = Modifier.heightIn(min = CompanionMinTouchTarget))
                }
            }
        },
        confirmButton = {
            TouchTextButton(enabled = !working && id.isNotBlank() && apiBase.isNotBlank(), onClick = {
                scope.launch {
                    working = true
                    repo.addSource(id, type, apiBase)
                        .onSuccess { onDone("已添加来源 $id") }
                        .onFailure { onDone(it.message ?: "添加失败") }
                    working = false
                }
            }) { Text("添加") }
        },
        dismissButton = { TouchTextButton(onClick = onDismiss, enabled = !working) { Text("取消") } },
    )
}

// ---------------------------------------------------------------- QQ

internal fun napCatStartStepLabel(step: NapCatStartStep?): String = AppText.get(when (step) {
    NapCatStartStep.PREPARING -> R.string.napcat_start_step_preparing
    NapCatStartStep.WAITING_DISPLAY -> R.string.napcat_start_step_display
    NapCatStartStep.LAUNCHING -> R.string.napcat_start_step_launch
    NapCatStartStep.WAITING_LOGIN_WINDOW -> R.string.napcat_start_step_window
    NapCatStartStep.WAITING_RENDER -> R.string.napcat_start_step_render
    NapCatStartStep.COMMITTING -> R.string.napcat_start_step_committing
    null -> R.string.napcat_starting
})

@Composable
internal fun rememberElapsedSeconds(active: Boolean, startedAtMillis: Long): Long {
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(active, startedAtMillis) {
        if (active) {
            while (true) {
                now = System.currentTimeMillis()
                delay(1000)
            }
        }
    }
    return if (active && startedAtMillis > 0L) ((now - startedAtMillis) / 1000L).coerceAtLeast(0L) else 0L
}

@Composable
internal fun QqScreen(
    context: Context,
    manager: io.astrbot.android.runtime.ManagerState,
    napcat: io.astrbot.android.runtime.NapCatState,
    desktop: io.astrbot.android.runtime.DesktopState,
    layout: CompanionWidthClass,
    onTakeover: () -> Unit,
    onMessage: (String) -> Unit,
    onQueued: (String?) -> Unit,
    onNavigate: (CompanionScreen) -> Unit = {},
) {
    val expanded = layout == CompanionWidthClass.EXPANDED
    val repo = remember { NapCatRepository(context) }
    val presets = remember { PresetRepository(context) }
    val scope = rememberCoroutineScope()
    var configuration by remember { mutableStateOf(repo.configuration()) }
    var probe by remember { mutableStateOf(NapCatProbe()) }
    var logs by remember { mutableStateOf("") }
    var showLogs by rememberSaveable { mutableStateOf(false) }
    var autoApprove by rememberSaveable { mutableStateOf(presets.autoApproveFriend()) }
    var autoBusy by remember { mutableStateOf(false) }
    var pendingReinstall by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmReinstall by rememberSaveable { mutableStateOf(false) }
    var installingDeb by remember { mutableStateOf(false) }
    var directQqBusy by remember { mutableStateOf(false) }
    val controlsScroll = rememberScrollState()
    val logsVisible = expanded || showLogs

    val pickDeb = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            installingDeb = true
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            runCatching { RuntimeService.command(context, "desktop-qq-install-deb", sourceUri = uri.toString()) }
                .onFailure { onMessage(it.message ?: "无法安装所选 deb") }
            installingDeb = false
        }
    }
    val diagnosticsExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) {
            runCatching { RuntimeService.command(context, "export-diagnostics", sourceUri = uri.toString()) }
                .onFailure { onMessage(it.message ?: "导出诊断日志失败") }
            onMessage("已开始导出诊断日志")
        }
    }
    val napcatElapsed = rememberElapsedSeconds(napcat.starting, napcat.startStartedAtMillis)
    val operationElapsed = rememberElapsedSeconds(manager.executing, manager.operationStartedAtMillis)

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, napcat.running, napcat.configuration, showLogs, expanded) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var tick = 0
            while (isActive) {
                if (tick % 2 == 0) {
                    configuration = withContext(Dispatchers.IO) { runCatching { repo.configuration() }.getOrDefault(configuration) }
                }
                if (configuration.programInstalled) {
                    val next = withContext(Dispatchers.IO) {
                        runCatching { repo.probe(queryLogin = false) }.getOrNull()
                    }
                    if (next != null) probe = next
                }
                if (logsVisible) logs = withContext(Dispatchers.IO) { runCatching { repo.diagnosticTail() }.getOrDefault("") }
                tick++
                delay(if (logsVisible) 1500 else 2500)
            }
        }
    }
    LaunchedEffect(manager.completedOperation, pendingReinstall) {
        if (pendingReinstall != null && manager.completedOperation == pendingReinstall) {
            pendingReinstall = null
            if (manager.error == null) {
                onMessage("QQ 已卸载，开始重新接管安装…")
                runCatching { RuntimeService.command(context, "napcat-oneclick") }
            } else onMessage(manager.error ?: "重装失败")
        }
    }

    // Same authoritative online state source as the home page (NapCatEngine monitorLoop).
    val account = napcat.onlineUin
    val controls: @Composable () -> Unit = {
        val errorText = if (napcat.starting) null else (napcat.error ?: manager.error)
        errorText?.let { ManagerNotice("QQ 接管错误", it.take(260), true) }
        ManagerSection("QQ 接管状态") {
            StatusLine("QQ 登录", when {
                !account.isNullOrBlank() -> "已登录 · $account"
                napcat.running && napcat.qrScanned -> "已扫码，请在手机 QQ 上确认登录…"
                napcat.running && napcat.qrExpired -> "二维码已过期，请点“刷新二维码”"
                napcat.running -> "等待扫码登录（NapCat.Shell 无窗口模式，二维码只在 App 页显示）"
                else -> "未登录"
            }, !account.isNullOrBlank())
            if (account.isNullOrBlank()) {
                StatusLine("登录二维码", when {
                    napcat.qrExpired -> "已过期，请点“刷新二维码”重新生成"
                    napcat.qrScanned -> "已被扫描，等待手机 QQ 确认"
                    napcat.qrCodeReady -> "已生成（点“打开二维码桌面”查看）"
                    napcat.running -> "正在生成 / 等待 cache/qrcode.png…"
                    napcat.webUiListening -> "NapCat 服务已监听，等待二维码生成…"
                    napcat.starting -> "生成中（${napCatStartStepLabel(napcat.startStep)}）"
                    else -> "未生成"
                }, when {
                    napcat.qrExpired -> false
                    napcat.qrScanned -> null
                    napcat.qrCodeReady -> true
                    else -> null
                })
            } else {
                StatusLine("登录二维码", "已登录，无需扫码", true)
            }
            if (manager.busy || napcat.busy || installingDeb) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(
                    manager.phase.ifBlank { "处理中…" } +
                        (if (manager.executing && manager.operationStartedAtMillis > 0L) " · 已用 ${operationElapsed}s" else ""),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (napcat.starting) {
                    Text(
                        "QQ 启动步骤：${napCatStartStepLabel(napcat.startStep)} · 已用 ${napcatElapsed}s（总超时 120 秒；可点下方“取消启动”）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            ManagerActionButton("QQ 扫码接管", onTakeover, Modifier.fillMaxWidth(), ActionTone.PRIMARY, enabled = true)
            var showDetails by rememberSaveable { mutableStateOf(false) }
            if (account.isNullOrBlank()) Text("首次接管会自动准备环境，下载并校验 Linux QQ，然后显示登录二维码。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = { showDetails = !showDetails }, modifier = Modifier.fillMaxWidth()) {
                Text(if (showDetails) "收起运行详情" else "查看运行环境、端口与启动项")
            }
            if (showDetails) {
                StatusLine("运行环境", if (manager.componentsReady) "已就绪" else if (manager.environmentInstalled) "基础环境已安装，组件待完成" else "未初始化",
                    manager.componentsReady)
                StatusLine("桌面组件", if (desktop.configuration.installed) (if (desktop.running) "已安装 · 运行中" else "已安装 · 未运行") else "未安装",
                    desktop.configuration.installed)
                StatusLine("QQ / NapCat", when {
                    !configuration.programInstalled -> "NapCat 未释放"
                    !configuration.qqInstalled -> "Linux QQ 未安装"
                    !configuration.injected -> "注入待修复"
                    else -> "NapCat ${configuration.version ?: ""} 已就绪"
                }, configuration.injected && configuration.qqInstalled)
                StatusLine("NapCat 进程", when {
                    napcat.running -> "运行中"
                    napcat.starting -> "启动中…（${napCatStartStepLabel(napcat.startStep)}，已用 ${napcatElapsed}s / 上限 120s）"
                    else -> "已停止" + if (napcat.lastStartDurationMs > 0L) "（上次启动 ${napcat.lastStartDurationMs / 1000}s）" else ""
                }, napcat.running)
                StatusLine("noVNC 二维码桌面", when {
                    !desktop.running -> "桌面未运行"
                    desktop.webUiReady -> "已就绪（Xvfb + x11vnc 5920 + noVNC 6081）"
                    desktop.vncReady -> "x11vnc 已监听，等待 noVNC"
                    else -> "桌面启动中（Xvfb/x11vnc/noVNC）"
                }, desktop.webUiReady)
                StatusLine("OneBot 反向 WS", if (napcat.astrBotPlatform) "已写入 AstrBot 配置" else "未配置", napcat.astrBotPlatform)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PortChip("OneBot 3001", probe.oneBotListening || napcat.oneBotListening)
                    PortChip("AstrBot 6199", probe.astrBotListening || napcat.astrBotListening)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                ManagerActionButton("好友私聊设置", { onNavigate(CompanionScreen.CHAT_SETTINGS_PRIVATE) },
                    Modifier.weight(1f), ActionTone.NEUTRAL, enabled = true)
                ManagerActionButton("群聊设置", { onNavigate(CompanionScreen.CHAT_SETTINGS_GROUP) },
                    Modifier.weight(1f), ActionTone.NEUTRAL, enabled = true)
            }
            if (showDetails || napcat.running || napcat.starting || configuration.qqInstalled || desktop.running) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    ManagerActionButton(if (desktop.running || napcat.running || napcat.starting) "打开二维码桌面" else "启动桌面二维码", {
                        if (desktop.running || napcat.running || napcat.starting) {
                            runCatching { context.startActivity(Intent(context, DesktopWebUiActivity::class.java)) }
                        } else {
                            runCatching { RuntimeService.command(context, "desktop-start") }
                            onMessage("正在启动桌面，稍后再次点击打开二维码")
                        }
                    }, Modifier.weight(1f), ActionTone.ACCENT, enabled = true)
                    val startingNow = napcat.starting
                    ManagerActionButton(
                        when {
                            startingNow -> "取消启动"
                            napcat.running -> "停止 NapCat"
                            else -> "启动 NapCat"
                        },
                        { runCatching { RuntimeService.command(context, if (startingNow || napcat.running) "napcat-stop" else "napcat-start") } },
                        Modifier.weight(1f),
                        if (startingNow || napcat.running) ActionTone.STOP else ActionTone.START,
                        enabled = when {
                            startingNow -> true
                            napcat.running -> true
                            else -> !manager.busy && configuration.injected && configuration.qqInstalled
                        },
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    ManagerActionButton("刷新二维码", {
                        runCatching { RuntimeService.command(context, "napcat-refresh-qr") }
                            .onFailure { onMessage(it.message ?: "刷新二维码失败") }
                    }, Modifier.weight(1f), ActionTone.RESTART,
                        enabled = !manager.busy && configuration.injected && napcat.running && account.isNullOrBlank())
                    ManagerActionButton("重启 QQ 窗口", {
                        runCatching { RuntimeService.command(context, "napcat-restart") }
                    }, Modifier.weight(1f), ActionTone.RESTART, enabled = !manager.busy && configuration.injected && configuration.qqInstalled)
                }
            }
        }
        ManagerSection("高级维护", padded = false) {
            var maintenance by rememberSaveable { mutableStateOf(false) }
            ManagerSettingsRow(if (maintenance) "收起维护工具" else "安装与修复",
                R.drawable.ic_restart, "本地安装包、账号应用与 NapCat 修复",
                divider = maintenance) { maintenance = !maintenance }
            if (maintenance) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    ManagerActionButton(if (directQqBusy) "正在启动 QQ…" else "直接启动 QQ（不注入）", {
                        directQqBusy = true
                        runCatching { RuntimeService.command(context, "napcat-direct-qq") }
                            .onFailure { onMessage(it.message ?: "直接启动 QQ 失败") }
                        onMessage("已切到桌面 QQ 登录（不注入 NapCat）；直接 QQ 与 NapCat 的 HOME 独立、登录态不共享，切回 NapCat 后仍需在二维码页重新扫码")
                        scope.launch { delay(800); directQqBusy = false }
                    }, Modifier.fillMaxWidth(), ActionTone.NEUTRAL,
                        enabled = !manager.busy && configuration.qqInstalled && !directQqBusy)
                    if (!configuration.injected && configuration.qqInstalled) {
                        ManagerActionButton("重新注入 NapCat 并启动", {
                            runCatching { RuntimeService.command(context, "napcat-reinject") }
                        }, Modifier.fillMaxWidth(), ActionTone.PRIMARY, enabled = !manager.busy)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        ManagerActionButton("登录后应用账号", {
                            runCatching { RuntimeService.command(context, "napcat-after-login") }
                        }, Modifier.weight(1f), ActionTone.NEUTRAL, enabled = !manager.busy && napcat.running && !account.isNullOrBlank())
                        ManagerActionButton("修复注入/刷新", {
                            runCatching { RuntimeService.command(context, "napcat-refresh") }
                        }, Modifier.weight(1f), ActionTone.RESTART, enabled = !manager.busy)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        ManagerActionButton(if (installingDeb) "正在准备 deb…" else "手动选择 QQ deb", {
                            pickDeb.launch(arrayOf("application/vnd.debian.binary-package", "application/octet-stream", "*/*"))
                        }, Modifier.weight(1f), ActionTone.NEUTRAL, enabled = !manager.busy && !installingDeb)
                        ManagerActionButton("重装 QQ", { confirmReinstall = true }, Modifier.weight(1f), ActionTone.STOP, enabled = !manager.busy)
                    }
                    ManagerActionButton("重放内置 NapCat 包", {
                        runCatching { RuntimeService.command(context, "napcat-bootstrap") }
                    }, Modifier.fillMaxWidth(), ActionTone.NEUTRAL, enabled = !manager.busy)
                }
            }
        }
        if (napcat.recentLog.isNotEmpty() || napcat.error != null) {
            ManagerSection("最近 20 行关键日志") {
                val lines = napcat.recentLog.takeLast(20)
                if (lines.isNotEmpty()) {
                    Text(lines.joinToString("\n"), style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                napcat.error?.let {
                    Text(it.take(400), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        }
        ManagerSection("QQ 接管帮助") {
            Text("NapCat.Shell 为无窗口模式：Ubuntu 桌面不会出现 QQ 登录窗口，登录二维码保存为 cache/qrcode.png，" +
                "只在本 App 的二维码页展示；二维码约 2 分钟过期，过期或扫码未确认时请点“刷新二维码”重新生成。" +
                "\n临时兜底步骤：① 点“直接启动 QQ（不注入）”，在 Ubuntu 桌面/noVNC 中显示官方 QQ 登录窗口并扫码；" +
                "② 登录后回到 QQ 页点“重新注入 NapCat 并启动”。注意：直接 QQ 使用 desktop/qq-home，NapCat 使用 napcat/qq-home，" +
                "两者 HOME 与登录态不共享；该入口只用于先显示官方 QQ 登录窗口，切回 NapCat 后仍需在本 App 二维码页重新扫码（不会自动复用登录态）。" +
                "\n失败后点“导出诊断日志”可获取启动命令、QQ 输出、登录探测、进程树、窗口树、端口探测与 NapCat 日志。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        ManagerSection("自动同意好友") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("自动同意 QQ 好友申请", style = MaterialTheme.typography.bodyMedium)
                    Text("仅处理 aiocqhttp 好友申请；默认开启，关闭后不再自动通过。", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = autoApprove, enabled = !autoBusy, onCheckedChange = { next ->
                    scope.launch {
                        autoBusy = true
                        val saved = runCatching { presets.setAutoApproveFriend(next) }.getOrDefault(false)
                        autoApprove = presets.autoApproveFriend()
                        autoBusy = false
                        onMessage(if (saved) "自动同意好友已${if (autoApprove) "开启" else "关闭"}" else "保存自动好友设置失败")
                    }
                })
            }
        }
    }

    if (expanded) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(
                Modifier.weight(0.49f).fillMaxHeight().verticalScroll(controlsScroll),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) { controls() }
            Column(Modifier.weight(0.51f).fillMaxHeight()
                .background(MaterialTheme.colorScheme.surfaceContainerLow, MaterialTheme.shapes.large).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ManagerGlyph(R.drawable.ic_logs)
                    Text("QQ / NapCat 日志", style = MaterialTheme.typography.titleMedium)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    ManagerActionButton("刷新日志", {
                        scope.launch { logs = withContext(Dispatchers.IO) { runCatching { repo.diagnosticTail() }.getOrDefault("") } }
                    }, Modifier.weight(1f), ActionTone.NEUTRAL)
                    ManagerActionButton("清空日志", {
                        runCatching { RuntimeService.command(context, "clear-logs", logCategory = LogCategory.NAPCAT.name) }
                        logs = ""
                    }, Modifier.weight(1f), ActionTone.STOP)
                    ManagerActionButton("导出诊断", {
                        diagnosticsExport.launch("astrbot-diagnostics.zip")
                    }, Modifier.weight(1f), ActionTone.NEUTRAL)
                }
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                ) {
                    Text(
                        logs.ifBlank { "暂无日志" },
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(10.dp),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }
    } else {
        Column(
            Modifier.fillMaxSize().verticalScroll(controlsScroll).padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            controls()
            ManagerSection("QQ / NapCat 日志") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    ManagerActionButton(if (showLogs) "收起日志" else "查看日志", { showLogs = !showLogs }, Modifier.weight(1f), ActionTone.NEUTRAL)
                    ManagerActionButton("刷新日志", {
                        scope.launch { logs = withContext(Dispatchers.IO) { runCatching { repo.diagnosticTail() }.getOrDefault("") } }
                    }, Modifier.weight(1f), ActionTone.NEUTRAL, enabled = showLogs)
                    ManagerActionButton("清空日志", {
                        runCatching { RuntimeService.command(context, "clear-logs", logCategory = LogCategory.NAPCAT.name) }
                        logs = ""
                    }, Modifier.weight(1f), ActionTone.STOP)
                }
                ManagerActionButton("导出诊断日志", {
                    diagnosticsExport.launch("astrbot-diagnostics.zip")
                }, Modifier.fillMaxWidth(), ActionTone.NEUTRAL)
                if (showLogs) {
                    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer) {
                        Text(
                            logs.ifBlank { "暂无日志" },
                            Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()).padding(10.dp),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }
        }
    }
    if (confirmReinstall) {
        AlertDialog(
            modifier = Modifier.widthIn(max = CompanionDialogMaxWidth),
            onDismissRequest = { confirmReinstall = false },
            title = { Text("重装 QQ") },
            text = { Text("将卸载 guest 内 Linux QQ 并重新下载/校验安装、注入 NapCat；AstrBot 数据、AI 配置、人格会保留，但需要重新扫码登录 QQ。") },
            confirmButton = {
                TouchTextButton(onClick = {
                    confirmReinstall = false
                    pendingReinstall = runCatching { RuntimeService.command(context, "desktop-qq-uninstall") }.getOrNull()
                }) { Text("确认重装") }
            },
            dismissButton = { TouchTextButton(onClick = { confirmReinstall = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun PortChip(label: String, ok: Boolean) {
    Surface(shape = RoundedCornerShape(6.dp), color = if (ok) Color(0x14159B71) else MaterialTheme.colorScheme.surfaceContainer) {
        Text("$label · ${if (ok) "监听" else "未监听"}", Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelSmall,
            color = if (ok) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// ---------------------------------------------------------------- Persona

internal data class PersonaGroupSection(
    val id: String,
    val name: String,
    val order: Int,
    val personas: List<CompanionPersona>,
)
private data class PersonaDraft(val prompt: String, val dialogs: String) : java.io.Serializable {
    constructor(persona: CompanionPersona) : this(persona.prompt, persona.beginDialogs.joinToString("\n"))
}

@Composable
internal fun PersonaScreen(
    context: Context,
    repo: CompanionPersonaRepository,
    snapshot: CompanionPersonaSnapshot,
    layout: CompanionWidthClass,
    onRefresh: suspend () -> Unit,
    onMessage: (String) -> Unit,
) {
    val expanded = layout == CompanionWidthClass.EXPANDED
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    val listScroll = rememberScrollState()
    val personaPane = rememberSaveableStateHolder()
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var previewId by rememberSaveable { mutableStateOf<String?>(null) }
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmAction by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedGroup by rememberSaveable { mutableStateOf("all") }
    // Only changed drafts and the active dialog live here. Both layouts use the same fields.
    var drafts by rememberSaveable { mutableStateOf(hashMapOf<String, PersonaDraft>()) }
    var beforeDialog by rememberSaveable { mutableStateOf<PersonaDraft?>(null) }
    var editError by rememberSaveable { mutableStateOf<String?>(null) }
    fun updateDraft(id: String, draft: PersonaDraft?) {
        drafts = HashMap(drafts).apply {
            if (draft == null) remove(id) else put(id, draft)
        }
    }
    fun clearDraft(id: String) {
        updateDraft(id, null)
        personaPane.removeState(id)
    }
    fun openEditor(persona: CompanionPersona) {
        beforeDialog = drafts[persona.id]
        updateDraft(persona.id, beforeDialog ?: PersonaDraft(persona))
        editError = null
        editingId = persona.id
    }
    LaunchedEffect(selectedGroup, snapshot.custom.isEmpty(), snapshot.dbReady) {
        if (selectedGroup == "custom" && snapshot.dbReady && snapshot.custom.isEmpty()) selectedGroup = "all"
    }
    val upgradeIds = snapshot.presets.filter { it.upgradeAvailable && it.id !in drafts }.map { it.id }.toSet()

    val allPersonas = remember(snapshot.presets, snapshot.custom) { snapshot.presets + snapshot.custom }
    val groupSections = remember(snapshot.presets) {
        snapshot.presets.groupBy { it.groupId }.map { (id, items) ->
            val first = items.first()
            PersonaGroupSection(id, first.groupName, first.groupOrder, items)
        }.sortedBy { it.order }
    }
    val filterChips: @Composable () -> Unit = {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(selected = selectedGroup == "all", onClick = { selectedGroup = "all" }, label = { Text("全部") })
            groupSections.forEach { group ->
                FilterChip(selected = selectedGroup == group.id, onClick = { selectedGroup = group.id },
                    label = { Text("${group.name} ${group.personas.size}") })
            }
            if (snapshot.custom.isNotEmpty()) {
                FilterChip(selected = selectedGroup == "custom", onClick = { selectedGroup = "custom" },
                    label = { Text("自定义人格 ${snapshot.custom.size}") })
            }
        }
    }
    val visibleGroups = when (selectedGroup) {
        "all" -> groupSections
        "custom" -> emptyList()
        else -> groupSections.filter { it.id == selectedGroup }
    }
    val showCustom = (selectedGroup == "all" || selectedGroup == "custom") && snapshot.custom.isNotEmpty()
    LaunchedEffect(expanded, selectedGroup, snapshot) {
        if (expanded) {
            val choices = buildList {
                if (selectedGroup != "custom") visibleGroups.forEach { addAll(it.personas) }
                if (showCustom) addAll(snapshot.custom)
            }
            if (allPersonas.isNotEmpty() && choices.none { it.id == selectedId }) {
                selectedId = (choices.firstOrNull { it.id == snapshot.defaultId } ?: choices.firstOrNull())?.id
            }
        }
    }

    suspend fun runAction(
        success: String,
        failurePrefix: String,
        refreshOnFailure: Boolean = false,
        action: suspend () -> Result<Unit>,
    ) {
        if (busy) return
        busy = true
        try {
            val result = action()
            val failure = result.exceptionOrNull()
            if (result.writeCommitted) {
                onMessage(failure?.message ?: success)
                onRefresh()
            } else {
                val reason = "$failurePrefix：${failure?.message ?: "操作未完成"}"
                if (editingId != null) editError = reason
                onMessage(reason)
                if (refreshOnFailure) onRefresh()
            }
        } finally {
            busy = false
        }
    }
    suspend fun saveDraft(id: String, prompt: String, dialogs: List<String>) {
        runAction("已保存人格「$id」", "保存失败") {
            val result = repo.savePersona(id, prompt, dialogs)
            if (result.writeCommitted) {
                clearDraft(id)
                if (editingId == id) {
                    editingId = null
                    beforeDialog = null
                    editError = null
                }
            }
            result
        }
    }

    val statusSection: @Composable () -> Unit = {
        ManagerSection("人格状态") {
            StatusLine("默认人格", snapshot.defaultId ?: "可爱（预置默认）", true)
            StatusLine("数据库", if (snapshot.dbReady) "已就绪" else "未初始化", snapshot.dbReady)
            if (!snapshot.dbReady) {
                Text(snapshot.error ?: "请先完成一键准备并启动一次 AstrBot，全部预置人格会由内置插件写入。",
                    style = MaterialTheme.typography.bodySmall, color = if (snapshot.error == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (upgradeIds.isNotEmpty()) {
                ManagerActionButton("更新内置人格（${upgradeIds.size}）", { confirmAction = "upgrade"; confirmId = null },
                    Modifier.fillMaxWidth(), ActionTone.PRIMARY, enabled = !busy)
            }
            if (snapshot.presets.any { it.upgradeAvailable && it.id in drafts }) {
                Text("有未保存草稿的人格会跳过更新。", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            ManagerActionButton("刷新人格列表", { scope.launch { onRefresh() } }, Modifier.fillMaxWidth(), ActionTone.NEUTRAL, enabled = !busy)
            Text("保存变更时，正在运行的 AstrBot 会短暂停止，完成后尝试重启。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    if (expanded) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(
                Modifier.weight(0.43f).fillMaxHeight().verticalScroll(listScroll),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                statusSection()
                filterChips()
                if (visibleGroups.isEmpty() && !showCustom) {
                    Text("这个分组还没有人格，换一个看看吧", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (selectedGroup != "custom") {
                    visibleGroups.forEach { group ->
                        ManagerSection("${group.name}（${group.personas.size}）") {
                            group.personas.forEach { persona ->
                                PersonaListRow(persona, snapshot.defaultId == persona.id, selectedId == persona.id) {
                                    selectedId = persona.id
                                }
                            }
                        }
                    }
                }
                if (showCustom) {
                    ManagerSection("自定义人格（${snapshot.custom.size}）") {
                        snapshot.custom.forEach { persona ->
                            PersonaListRow(persona, snapshot.defaultId == persona.id, selectedId == persona.id) {
                                selectedId = persona.id
                            }
                        }
                    }
                }
            }
            Column(
                Modifier.weight(0.58f).fillMaxHeight().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val selected = allPersonas.firstOrNull { it.id == selectedId }
                if (selected == null) {
                    ManagerSection("人格详情") {
                        if (allPersonas.isEmpty()) {
                            Text("暂无人格数据。请先完成一键准备并启动一次 AstrBot。",
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                        } else {
                            Text("从左侧列表选择一个人格，可在此预览提示词、编辑内容、保存、设为默认、恢复预置或删除。",
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                } else {
                    personaPane.SaveableStateProvider(selected.id) {
                        ExpandedPersonaPanel(
                            persona = selected,
                            isDefault = snapshot.defaultId == selected.id,
                            dbReady = snapshot.dbReady,
                            busy = busy,
                            draft = drafts[selected.id] ?: PersonaDraft(selected),
                            onDraftChange = { value ->
                                updateDraft(selected.id, value.takeUnless { it == PersonaDraft(selected) })
                            },
                            onSave = { prompt, dialogs ->
                                scope.launch { saveDraft(selected.id, prompt, dialogs) }
                            },
                            onSetDefault = { confirmAction = "default"; confirmId = selected.id },
                            onRestore = { confirmAction = "restore"; confirmId = selected.id },
                            onDelete = { confirmAction = "delete"; confirmId = selected.id },
                        )
                    }
                }
            }
        }
    } else {
        Column(
            Modifier.fillMaxSize().verticalScroll(listScroll).padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            statusSection()
            filterChips()
            if (visibleGroups.isEmpty() && !showCustom) {
                Text("这个分组还没有人格，换一个看看吧", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (selectedGroup != "custom") {
                visibleGroups.forEach { group ->
                    ManagerSection("${group.name}（${group.personas.size}）") {
                        group.personas.forEach { persona ->
                            PersonaCard(
                                persona = persona, isDefault = snapshot.defaultId == persona.id, dbReady = snapshot.dbReady, busy = busy,
                                onPreview = { previewId = persona.id },
                                onEdit = { openEditor(persona) },
                                onSetDefault = { confirmAction = "default"; confirmId = persona.id },
                                onRestore = { confirmAction = "restore"; confirmId = persona.id },
                                onDelete = { confirmAction = "delete"; confirmId = persona.id },
                            )
                        }
                    }
                }
            }
            if (showCustom) {
                ManagerSection("自定义人格（${snapshot.custom.size}）") {
                    snapshot.custom.forEach { persona ->
                        PersonaCard(
                            persona = persona, isDefault = snapshot.defaultId == persona.id, dbReady = snapshot.dbReady, busy = busy,
                            onPreview = { previewId = persona.id },
                            onEdit = { openEditor(persona) },
                            onSetDefault = { confirmAction = "default"; confirmId = persona.id },
                            onRestore = {},
                            onDelete = { confirmAction = "delete"; confirmId = persona.id },
                        )
                    }
                }
            }
        }
    }

    val previewPersona = allPersonas.firstOrNull { it.id == previewId }
    if (previewPersona != null) {
        AlertDialog(
            modifier = Modifier.widthIn(max = CompanionDialogMaxWidth),
            onDismissRequest = { previewId = null },
            title = { Text("预览 · ${previewPersona.displayName}") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (previewPersona.summary.isNotBlank() || previewPersona.category.isNotBlank()) {
                        Text(listOf(previewPersona.category, previewPersona.summary).filter { it.isNotBlank() }.joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    PersonaSamples(previewPersona)
                    if (previewPersona.beginDialogs.isNotEmpty()) {
                        Text("开场白：", style = MaterialTheme.typography.titleSmall)
                        Text(previewPersona.beginDialogs.joinToString("\n"), style = MaterialTheme.typography.bodySmall)
                    }
                    Text("提示词：", style = MaterialTheme.typography.titleSmall)
                    Text(previewPersona.prompt.ifBlank { "（空）" }, style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace)
                }
            },
            confirmButton = { TouchTextButton(onClick = { previewId = null }) { Text("关闭") } },
        )
    }
    editingId?.let { id ->
        // Keep the text available to copy even if a refresh removes the database row.
        val draft = drafts[id] ?: return@let
        PersonaEditDialog(
            id = id, draft = draft, busy = busy, error = editError,
            onChange = { updateDraft(id, it); editError = null },
            onDismiss = {
                if (!busy) {
                    updateDraft(id, beforeDialog)
                    editingId = null
                    beforeDialog = null
                    editError = null
                }
            },
            onSave = { prompt, dialogs ->
                scope.launch { saveDraft(id, prompt, dialogs) }
            },
        )
    }
    if (confirmAction == "upgrade" && upgradeIds.isNotEmpty()) {
        AlertDialog(
            modifier = Modifier.widthIn(max = CompanionDialogMaxWidth),
            onDismissRequest = { confirmAction = null },
            title = { Text("更新 ${upgradeIds.size} 个内置人格？") },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("仅更新仍使用旧版原文的提示词和开场白。跳过已修改、已删除和有未保存草稿的人格。默认选择、工具和技能保持不变。")
                    Text(upgradeIds.joinToString("、"), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("如果 AstrBot 正在运行，更新时会短暂停止并尝试重启。")
                }
            },
            confirmButton = {
                TouchTextButton(onClick = {
                    confirmAction = null
                    scope.launch {
                        runAction("已检查并更新内置人格", "更新失败") {
                            repo.upgradePresets(upgradeIds).also { result ->
                                if (result.writeCommitted) upgradeIds.forEach { personaPane.removeState(it) }
                            }
                        }
                    }
                }, enabled = !busy) { Text("确认更新") }
            },
            dismissButton = { TouchTextButton(onClick = { confirmAction = null }) { Text("取消") } },
        )
    }
    val confirmPersona = allPersonas.firstOrNull { it.id == confirmId }
    if (confirmAction != null && confirmPersona != null) {
        val action = confirmAction!!
        val (title, text, confirmLabel) = when (action) {
            "default" -> Triple("设为默认人格", "将默认人格切换为「${confirmPersona.id}」，写入 AstrBot 配置并重启。", "设为默认")
            "restore" -> Triple("恢复默认人格", "将「${confirmPersona.id}」恢复为预置内容，覆盖你对它的修改。", "恢复默认")
            else -> Triple("删除人格", "从 AstrBot SQLite 删除「${confirmPersona.id}」，重启后不会复活；可用“恢复默认”重新创建。", "删除")
        }
        AlertDialog(
            modifier = Modifier.widthIn(max = CompanionDialogMaxWidth),
            onDismissRequest = { confirmAction = null; confirmId = null },
            title = { Text(title) },
            text = { Text(text) },
            confirmButton = {
                TouchTextButton(onClick = {
                    confirmAction = null
                    confirmId = null
                    scope.launch {
                        when (action) {
                            "default" -> runAction("已设为默认「${confirmPersona.id}」", "设置默认失败", refreshOnFailure = true) {
                                repo.setDefault(confirmPersona.id)
                            }
                            "restore" -> runAction("已恢复「${confirmPersona.id}」", "恢复失败") {
                                repo.restoreDefault(confirmPersona.id).also { if (it.writeCommitted) clearDraft(confirmPersona.id) }
                            }
                            else -> runAction("已删除「${confirmPersona.id}」", "删除失败") {
                                repo.deletePersona(confirmPersona.id).also { result ->
                                    if (result.writeCommitted) {
                                        clearDraft(confirmPersona.id)
                                        if (selectedId == confirmPersona.id) selectedId = null
                                    }
                                }
                            }
                        }
                    }
                }) { Text(confirmLabel) }
            },
            dismissButton = { TouchTextButton(onClick = { confirmAction = null; confirmId = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun PersonaListRow(persona: CompanionPersona, isDefault: Boolean, selected: Boolean, onClick: () -> Unit) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth().heightIn(min = CompanionMinTouchTarget).clickable(onClick = onClick),
    ) {
        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(persona.displayName, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                if (isDefault) Text("默认", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                Text(when {
                    persona.upgradeAvailable -> " · 可更新"
                    persona.inDb -> " · 已入库"
                    else -> " · 未入库"
                }, style = MaterialTheme.typography.labelSmall,
                    color = if (persona.inDb) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(persona.summaryOrFallback,
                style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            val metaLine = (listOf(persona.category) + persona.tags.take(2)).filter { it.isNotBlank() }.joinToString(" · ")
            if (metaLine.isNotBlank()) {
                Text(metaLine, style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun PersonaSamples(persona: CompanionPersona) {
    val example = persona.examples.lastOrNull() ?: return
    var more by rememberSaveable(persona.id) { mutableStateOf(false) }
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(if (persona.upgradeAvailable) "新版预设示例 · 待更新" else "内置风格示例",
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            Text("你  ·  " + example.first, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(example.second, style = MaterialTheme.typography.bodyMedium)
            if (more) {
                if (persona.scenes.isNotEmpty()) {
                    Text(persona.scenes.joinToString("  /  "), style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary)
                }
                persona.examples.dropLast(1).forEach { pair ->
                    Text("你  ·  " + pair.first, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(pair.second, style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (persona.examples.size > 1) {
                TouchTextButton(onClick = { more = !more }) { Text(if (more) "收起对话" else "查看连续对话") }
            }
        }
    }
}

@Composable
private fun ExpandedPersonaPanel(
    persona: CompanionPersona,
    isDefault: Boolean,
    dbReady: Boolean,
    busy: Boolean,
    draft: PersonaDraft,
    onDraftChange: (PersonaDraft) -> Unit,
    onSave: (String, List<String>) -> Unit,
    onSetDefault: () -> Unit,
    onRestore: () -> Unit,
    onDelete: () -> Unit,
) {
    val (prompt, dialogs) = draft
    val editable = dbReady && persona.inDb && !busy
    ManagerSection("人格详情 · ${persona.id}") {
        StatusLine("默认状态", if (isDefault) "当前默认" else "非默认", isDefault)
        StatusLine("入库状态", if (persona.inDb) "已入库" else "未入库（可从下方恢复预置）", persona.inDb)
        if (!dbReady) {
            Text("数据库尚未初始化：请先完成一键准备并启动一次 AstrBot。", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error)
        }
        PersonaSamples(persona)
        OutlinedTextField(
            value = prompt,
            onValueChange = { onDraftChange(draft.copy(prompt = it)) },
            label = { Text("系统提示词（system_prompt）") },
            enabled = editable,
            maxLines = 9,
            modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp),
        )
        OutlinedTextField(
            value = dialogs,
            onValueChange = { onDraftChange(draft.copy(dialogs = it)) },
            label = { Text("开场白（每行一条，可留空）") },
            enabled = editable,
            modifier = Modifier.fillMaxWidth().heightIn(min = 90.dp),
        )
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        ManagerActionButton("保存人格", {
            onSave(prompt, dialogs.lines().map { it.trim() }.filter { it.isNotEmpty() })
        }, Modifier.fillMaxWidth(), ActionTone.PRIMARY, enabled = editable && prompt.isNotBlank())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            ManagerActionButton("设为默认", onSetDefault, Modifier.weight(1f), ActionTone.ACCENT,
                enabled = !busy && dbReady && persona.inDb && !isDefault)
            if (persona.preset) {
                ManagerActionButton(if (persona.inDb) "恢复默认" else "重建预置", onRestore, Modifier.weight(1f),
                    ActionTone.NEUTRAL, enabled = !busy && dbReady)
            }
        }
        if (persona.inDb) {
            ManagerActionButton("删除人格", onDelete, Modifier.fillMaxWidth(), ActionTone.STOP,
                enabled = !busy && dbReady && !isDefault)
        }
    }
}

@Composable
private fun PersonaCard(
    persona: CompanionPersona,
    isDefault: Boolean,
    dbReady: Boolean,
    busy: Boolean,
    onPreview: () -> Unit,
    onEdit: () -> Unit,
    onSetDefault: () -> Unit,
    onRestore: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(persona.displayName, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                if (isDefault) Text("默认", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                if (persona.upgradeAvailable) Text(" · 可更新", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                else if (persona.inDb) Text(" · 已入库", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
                else Text(" · 未入库", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(persona.summaryOrFallback,
                style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            val metaLine = (listOf(persona.category) + persona.tags.take(2)).filter { it.isNotBlank() }.joinToString(" · ")
            if (metaLine.isNotBlank()) {
                Text(metaLine, style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TouchTextButton(onClick = onPreview, enabled = !busy) { Text("预览") }
                TouchTextButton(onClick = onEdit, enabled = !busy && dbReady && persona.inDb) { Text("编辑") }
                TouchTextButton(onClick = onSetDefault, enabled = !busy && dbReady && persona.inDb && !isDefault) { Text("设为默认") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (persona.preset) {
                    TouchTextButton(onClick = onRestore, enabled = !busy && dbReady) { Text(if (persona.inDb) "恢复默认" else "重建预置") }
                }
                TouchTextButton(onClick = onDelete, enabled = !busy && dbReady && persona.inDb && !isDefault) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun PersonaEditDialog(
    id: String,
    draft: PersonaDraft,
    busy: Boolean,
    error: String?,
    onChange: (PersonaDraft) -> Unit,
    onDismiss: () -> Unit,
    onSave: (String, List<String>) -> Unit,
) {
    val (prompt, dialogs) = draft
    AlertDialog(
        modifier = Modifier.widthIn(max = CompanionDialogMaxWidth),
        onDismissRequest = onDismiss,
        title = { Text("编辑人格 · $id") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (error != null) {
                    Text("$error。草稿已保留，可复制内容或重试。", color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                }
                OutlinedTextField(prompt, { onChange(draft.copy(prompt = it)) }, readOnly = busy, label = { Text("系统提示词（system_prompt）") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp, max = 260.dp))
                OutlinedTextField(dialogs, { onChange(draft.copy(dialogs = it)) }, readOnly = busy, label = { Text("开场白（每行一条，可留空）") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 80.dp))
            }
        },
        confirmButton = {
            TouchTextButton(enabled = !busy && prompt.isNotBlank(), onClick = {
                onSave(prompt, dialogs.lines().map { it.trim() }.filter { it.isNotEmpty() })
            }) { Text(if (busy) "保存中…" else "保存") }
        },
        dismissButton = { TouchTextButton(onClick = onDismiss, enabled = !busy) { Text("取消") } },
    )
}

// ---------------------------------------------------------------- Permissions

@Composable
internal fun PermissionsScreen(context: Context) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var revision by remember { mutableIntStateOf(0) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var feedbackIsError by remember { mutableStateOf(false) }
    fun refresh() { revision++ }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                revision++
                feedback = null
                feedbackIsError = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val notificationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }
    val notifications = remember(context, revision) { permissionNotifications(context) }
    val battery = remember(context, revision) { permissionBatteryExempt(context) }
    val unknownSources = remember(context, revision) { permissionUnknownSources(context) }
    val serviceRunning = remember(revision) {
        RuntimeStore.state.value.services[ServiceId.ASTRBOT]?.process != ProcessState.STOPPED
    }

    fun openNotificationSettings() {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        }.onFailure { openAppDetails(context) }
    }
    fun openBatterySettings() {
        val launch = openBatteryOptimizationSettings(context, alreadyExempt = battery)
        feedback = launch.message
        feedbackIsError = launch.route == null
        if (launch.message != null && launch.route == null) {
            Toast.makeText(context, launch.message, Toast.LENGTH_LONG).show()
        }
    }
    fun openUnknownSources() {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
        }.onFailure { openAppDetails(context) }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ManagerSection("权限与降级") {
            Text("权限不会阻塞本地功能，但缺失时会影响后台存活、通知与手动安装。返回本页时会自动重新检测，也可点击“刷新状态”手动刷新。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ManagerActionButton("刷新状态", { refresh() }, Modifier.fillMaxWidth(), ActionTone.NEUTRAL)
            feedback?.let {
                Text(it, style = MaterialTheme.typography.bodySmall,
                    color = if (feedbackIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        PermissionCard(
            title = "通知权限（Android 13+）",
            granted = notifications,
            why = "用于显示运行时前台服务通知、QQ 扫码/掉线状态和快捷停止入口。",
            actionLabel = if (Build.VERSION.SDK_INT >= 33 && !notifications) "请求通知权限" else "打开通知设置",
            onAction = {
                if (Build.VERSION.SDK_INT >= 33 && !notifications) notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                else openNotificationSettings()
            },
            degrade = "被拒绝：前台服务仍运行，但通知栏不显示状态与快捷操作，首页会保留权限提示。",
        )
        PermissionCard(
            title = "忽略电池优化",
            granted = battery,
            why = "减少系统省电/Doze 对 PRoot、AstrBot、QQ 长连接的后台清理。",
            actionLabel = if (battery) "查看电池优化列表" else "申请忽略电池优化",
            onAction = { openBatterySettings() },
            degrade = "未授权：服务仍可在前台运行，但切后台/熄屏后可能被系统清理；可稍后在系统设置中加入白名单。",
        )
        PermissionCard(
            title = "安装未知来源应用",
            granted = unknownSources,
            why = "仅用于将来从发布页手动下载 APK 更新；应用不会静默安装。",
            actionLabel = if (unknownSources) "已允许 · 查看设置" else "前往允许安装",
            onAction = { openUnknownSources() },
            degrade = "未授权：检查更新与打开发布页仍可用，但无法直接安装下载的 APK，需在系统设置中允许后重试。",
        )
        PermissionCard(
            title = "前台服务（运行服务）",
            granted = serviceRunning || true,
            statusText = if (serviceRunning) "已声明 · 正在运行" else "已声明 · 未运行",
            why = "保持 PRoot/AstrBot/QQ/NapCat 在切后台时存活，并在通知栏显示持续状态。",
            actionLabel = "打开应用详情",
            onAction = { openAppDetails(context) },
            degrade = "系统不单独授予前台服务权限；若系统限制后台启动，退后台后可能停止，重新回到应用内启动即可。",
        )
        ManagerSection("本地端口说明") {
            StatusLine("AstrBot Dashboard", "127.0.0.1:6185", null)
            StatusLine("OneBot 正向 WS", "127.0.0.1:3001", null)
            StatusLine("AstrBot 反向 WS", "127.0.0.1:6199", null)
            StatusLine("noVNC 二维码桌面", "127.0.0.1:6081", null)
            Text("本地端口不需要单独授权，但依赖 INTERNET/ACCESS_NETWORK_STATE 权限；仅回环地址允许明文 HTTP，局域网访问默认关闭。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun openAppDetails(context: Context) {
    runCatching {
        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
    }
}

@Composable
private fun PermissionCard(
    title: String,
    granted: Boolean,
    why: String,
    actionLabel: String,
    onAction: () -> Unit,
    degrade: String,
    statusText: String? = null,
) {
    ManagerSection(title) {
        Text(if (statusText != null) statusText else if (granted) "已授权" else "未授权",
            style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
            color = if (granted) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error)
        Text("为什么需要：$why", style = MaterialTheme.typography.bodySmall)
        Text("拒绝后的降级：$degrade", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        ManagerActionButton(actionLabel, onAction, Modifier.fillMaxWidth(), ActionTone.NEUTRAL)
    }
}

// ---------------------------------------------------------------- Settings

@Composable
internal fun SettingsScreen(
    context: Context,
    manager: io.astrbot.android.runtime.ManagerState,
    provider: ProviderSnapshot,
    persona: CompanionPersonaSnapshot,
    updateState: CompanionUpdateUiState,
    layout: CompanionWidthClass,
    section: String?,
    onSection: (String?) -> Unit,
    onNavigate: (CompanionScreen) -> Unit,
    onTakeover: () -> Unit,
    onMessage: (String) -> Unit,
) {
    val expanded = LocalStarWindow.current.splitSettings
    val notificationOk = permissionNotifications(context)
    val batteryOk = permissionBatteryExempt(context)
    val active = section ?: if (expanded) "通用" else null
    val menuScroll = rememberScrollState()
    Row(Modifier.fillMaxSize().padding(start = if (expanded) 20.dp else 0.dp)) {
        if (expanded || active == null) {
            val menu = if (expanded) Modifier.width(minOf(352.dp, (LocalStarWindow.current.contentWidth - 20.dp) * .37f)) else Modifier.fillMaxWidth()
            Column(menu.fillMaxHeight().verticalScroll(menuScroll)
                .padding(horizontal = if (expanded) 0.dp else 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SettingsMenuList(active, provider, persona, updateState, notificationOk, batteryOk, onSection, onNavigate)
                if (!LocalStarWindow.current.tablet) ManagerActionButton("返回首页",
                    { onNavigate(CompanionScreen.HOME) }, Modifier.fillMaxWidth(), ActionTone.NEUTRAL)
            }
        }
        if (active != null) {
            Box(Modifier.weight(1f).fillMaxHeight()) {
                when (active) {
                    "通用" -> GeneralSettings(context)
                    "运行" -> RuntimeSettings(context, manager, onMessage)
                    "账号保护" -> AccountProtectionSettings(context, onMessage)
                    "AI安全" -> AiSecuritySettings(context, onMessage)
                    "数据" -> DataSettings(context, manager, onMessage)
                    "关于/许可证" -> AboutSettings(context)
                    else -> ManagerSection("设置") { Text("请选择设置分组。") }
                }
            }
        }
    }
}

@Composable
private fun SettingsMenuList(
    active: String?,
    provider: ProviderSnapshot,
    persona: CompanionPersonaSnapshot,
    updateState: CompanionUpdateUiState,
    notificationOk: Boolean,
    batteryOk: Boolean,
    onSection: (String?) -> Unit,
    onNavigate: (CompanionScreen) -> Unit,
) {
    ManagerSection("应用与运行", padded = false) {
        SettingsMenuRow("通用", R.drawable.ic_settings, "语言与基础偏好", active) { onSection("通用") }
        SettingsMenuRow("运行", R.drawable.ic_restart, "运行环境、AstrBot 启停、修复与版本", active) { onSection("运行") }
        SettingsMenuRow("权限", R.drawable.ic_notification,
            "通知${if (notificationOk) "已授权" else "未授权"} · 电池优化${if (batteryOk) "已忽略" else "未忽略"}", active) {
            onNavigate(CompanionScreen.PERMISSIONS)
        }
        SettingsMenuRow("数据", R.drawable.ic_backup, "原版迁移、导出/导入备份、清理日志与缓存", active, divider = false) { onSection("数据") }
    }
    ManagerSection("机器人", padded = false) {
        SettingsMenuRow("AI", R.drawable.ic_ai, "已配置 ${provider.sources.count { it.id in provider.keyConfigured }} 个来源密钥 · 已启用 ${provider.models.count { it.enable }} 个模型", active) {
            onNavigate(CompanionScreen.AI)
        }
        SettingsMenuRow("QQ", R.drawable.platform_qq, "QQ 接管、扫码、日志与自动好友", active) { onNavigate(CompanionScreen.QQ) }
        SettingsMenuRow("人格", R.drawable.ic_persona, "默认：${persona.defaultId ?: "可爱"} · 预置 ${persona.presets.size} 个", active) {
            onNavigate(CompanionScreen.PERSONA)
        }
        SettingsMenuRow("好友私聊设置", R.drawable.ic_chat_private, "回复开关、模型与独立记忆", active) {
            onNavigate(CompanionScreen.CHAT_SETTINGS_PRIVATE)
        }
        SettingsMenuRow("群聊设置", R.drawable.ic_tasks, "智能参与、频率与独立记忆", active, divider = false) {
            onNavigate(CompanionScreen.CHAT_SETTINGS_GROUP)
        }
    }
    ManagerSection("安全与保护", padded = false) {
        SettingsMenuRow("账号保护", R.drawable.ic_ai, "默认保守 · 限频、群聊/私聊、内容过滤、夜间与异常保护", active) { onSection("账号保护") }
        SettingsMenuRow("AI安全", R.drawable.ic_ai, "AI 思考强度（默认高）与默认拒绝安全策略", active, divider = false) { onSection("AI安全") }
    }
    ManagerSection("版本信息", padded = false) {
        SettingsMenuRow("检查更新", R.drawable.ic_update,
            if (updateState.hasUpdate) "原版有新版本可查看" else "当前 v${BuildConfig.VERSION_NAME}", active) {
            onNavigate(CompanionScreen.UPDATE)
        }
        SettingsMenuRow("关于/许可证", R.drawable.ic_document, "伴星版本、MIT/LICENSE 与第三方声明", active, divider = false) { onSection("关于/许可证") }
    }
}

@Composable
private fun SettingsMenuRow(title: String, icon: Int, subtitle: String, active: String?, divider: Boolean = true, onClick: () -> Unit) {
    Surface(
        color = if (active == title) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
        shape = MaterialTheme.shapes.medium,
    ) {
        ManagerSettingsRow(title, icon, subtitle, divider = divider, onClick = onClick)
    }
}

private fun Int.ifZero(fallback: Int): Int = if (this == 0) fallback else this

@Composable
private fun GeneralSettings(context: Context) {
    var language by rememberSaveable { mutableStateOf(AppLanguage.selected(context)) }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ManagerSection("通用") {
            StatusLine("应用名称", "伴星", null)
            StatusLine("包名", context.packageName, null)
            StatusLine("语言", language.displayName, null)
            AppLanguage.entries.forEach { option ->
                Row(
                    Modifier.fillMaxWidth().clickable {
                        AppLanguage.set(context, option)
                        language = option
                        (context as? android.app.Activity)?.recreate()
                    }.padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = language == option, onClick = null)
                    Spacer(Modifier.width(8.dp))
                    Text(option.displayName, style = MaterialTheme.typography.bodyMedium)
                }
            }
            Text("部分系统界面与 Ball 资源随语言设置切换；核心页面以简体中文展示。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun RuntimeSettings(
    context: Context,
    manager: io.astrbot.android.runtime.ManagerState,
    onMessage: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val astrbot = manager.services[ServiceId.ASTRBOT]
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
        }.onFailure { onMessage(it.message ?: "运行指令发送失败") }
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ManagerSection("运行环境") {
            StatusLine("初始化", if (manager.environmentInstalled) "已初始化" else "未初始化", manager.environmentInstalled)
            StatusLine("组件", if (manager.componentsReady) "已就绪" else "待完成", manager.componentsReady)
            StatusLine("AstrBot", when {
                astrbot?.process == ProcessState.RUNNING -> "运行中"
                astrbot?.desiredRunning == true -> "启动中"
                astrbot?.process == ProcessState.CRASHED -> "异常退出"
                else -> "已停止"
            }, astrbot?.process == ProcessState.RUNNING)
            manager.versions.forEach { (name, value) -> StatusLine(name, value, null) }
            manager.versionNotice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            manager.watchdogRecovery?.let { StatusLine("自动恢复", it, true) }
            if (manager.busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(manager.phase, style = MaterialTheme.typography.bodySmall)
            }
            ManagerActionButton("一键准备 / 初始化运行环境", {
                dispatch("initialize")
            }, Modifier.fillMaxWidth(), ActionTone.PRIMARY, enabled = !manager.busy)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                ManagerActionButton("启动 AstrBot", {
                    dispatch("start", ServiceId.ASTRBOT)
                }, Modifier.weight(1f), ActionTone.START, enabled = !manager.busy && manager.componentsReady)
                ManagerActionButton("停止 AstrBot", {
                    dispatch("stop", ServiceId.ASTRBOT)
                }, Modifier.weight(1f), ActionTone.STOP, enabled = !manager.busy)
            }
            ManagerActionButton("修复环境", {
                dispatch("repair-environment")
                onMessage("已提交环境修复")
            }, Modifier.fillMaxWidth(), ActionTone.RESTART, enabled = !manager.busy)
        }
        ManagerSection("本地端口") {
            StatusLine("AstrBot Dashboard", "127.0.0.1:6185", null)
            StatusLine("OneBot 正向 WS", "127.0.0.1:3001", null)
            StatusLine("AstrBot 反向 WS", "127.0.0.1:6199", null)
            StatusLine("noVNC 桌面 / 二维码", "127.0.0.1:6081", null)
        }
    }
    storageAdvice?.let { advice ->
        RuntimeStorageDialog(advice, onContinue = {
            storageAdvice = null
            runCatching { RuntimeService.command(context, "initialize") }
                .onFailure { onMessage(it.message ?: "运行指令发送失败") }
        }, onDismiss = { storageAdvice = null })
    }
}

@Composable
private fun DataSettings(
    context: Context,
    manager: io.astrbot.android.runtime.ManagerState,
    onMessage: (String) -> Unit,
) {
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) {
            runCatching { RuntimeService.command(context, "export-backup", sourceUri = uri.toString(), backupSelectionMask = 5) }
                .onFailure { onMessage(it.message ?: "导出失败") }
            onMessage("已开始导出 AstrBot + QQ 数据备份")
        }
    }
    val diagnosticsExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) {
            runCatching { RuntimeService.command(context, "export-diagnostics", sourceUri = uri.toString()) }
                .onFailure { onMessage(it.message ?: "导出诊断包失败") }
            onMessage("已开始导出诊断包（含日志/观察快照/OneBot 状态）")
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                RuntimeService.command(context, "prepare-backup", sourceUri = uri.toString())
            }.onFailure { onMessage(it.message ?: "导入校验失败") }
            onMessage("正在校验导入包，完成后在下方确认应用")
        }
    }
    val free = manager.storageSpace.availableBytes
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ManagerSection("从原版迁移") {
            Text("如果你之前安装过旧版“伴星”，请先在旧版导出便携备份，再在这里选择 ZIP。由于 Android 的签名和包名限制，新版不能直接覆盖旧版安装，但可以安全迁移 AstrBot 与 QQ 数据。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ManagerActionButton("选择原版备份并校验", { importLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                Modifier.fillMaxWidth(), ActionTone.PRIMARY, enabled = !manager.busy,
                description = "选择旧版伴星导出的备份文件并校验内容")
        }
        ManagerSection("存储与备份") {
            StatusLine("可用空间", free?.let { android.text.format.Formatter.formatShortFileSize(context, it) } ?: "未知", null)
            val snapshots = MutationSafety.snapshotCount(context)
            StatusLine("配置自动快照", if (snapshots == 0) "暂无" else "已保留 $snapshots 份", snapshots > 0)
            StatusLine("便携备份状态", if (manager.portableImport != null) "已校验，待确认应用" else "未选择导入包", null)
            ManagerActionButton("导出备份（AstrBot + QQ）", { exportLauncher.launch("companion-backup.zip") },
                Modifier.fillMaxWidth(), ActionTone.PRIMARY, enabled = !manager.busy)
            ManagerActionButton("导出诊断包（日志/观察/OneBot）", { diagnosticsExport.launch("astrbot-diagnostics.zip") },
                Modifier.fillMaxWidth(), ActionTone.NEUTRAL, enabled = !manager.busy)
            ManagerActionButton("选择备份并校验导入", { importLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                Modifier.fillMaxWidth(), ActionTone.NEUTRAL, enabled = !manager.busy)
            if (manager.portableImport != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    ManagerActionButton("确认应用导入", {
                        runCatching { RuntimeService.command(context, "apply-backup") }
                        onMessage("正在应用导入并恢复服务")
                    }, Modifier.weight(1f), ActionTone.RESTART, enabled = !manager.busy)
                    ManagerActionButton("放弃导入", {
                        runCatching { RuntimeService.command(context, "discard-backup") }
                        onMessage("已放弃待导入备份")
                    }, Modifier.weight(1f), ActionTone.STOP, enabled = !manager.busy)
                }
            }
            Text("备份包含 AstrBot data 与 Linux QQ 会话数据；备份不含 API Key（导出时自动脱敏清空），恢复后需重填密钥。换机后 QQ 仍可能需要重新扫码。导入前会校验，失败不会覆盖现有数据。便携备份不含 App/NapCat 日志，排查问题请导出诊断包。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("诊断包包含 manager/astrbot/napcat/desktop 日志、设备/版本/构建信息、observer 快照与 OneBot 状态；token 自动脱敏。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        ManagerSection("清理") {
            ManagerActionButton("清空全部运行日志", {
                runCatching { RuntimeService.command(context, "clear-all-logs") }
                onMessage("已清空日志")
            }, Modifier.fillMaxWidth(), ActionTone.STOP, enabled = !manager.busy)
            ManagerActionButton("清理应用缓存目录", {
                runCatching { context.cacheDir.listFiles()?.forEach { it.deleteRecursively() } }
                onMessage("已清理缓存目录（不影响用户数据）")
            }, Modifier.fillMaxWidth(), ActionTone.NEUTRAL)
            Text("清理缓存不会删除 AstrBot 配置、人格、QQ 登录数据与备份。", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun AboutSettings(context: Context) {
    var text by rememberSaveable { mutableStateOf<String?>(null) }
    var title by rememberSaveable { mutableStateOf("") }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ManagerSection("关于") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Image(painterResource(R.drawable.app_logo), contentDescription = "伴星", modifier = Modifier.size(52.dp))
                Column {
                    Text("伴星", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text("AstrBot + NapCat + Linux QQ 本地 AI 机器人", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            StatusLine("版本", "${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）", null)
            StatusLine("包名", context.packageName, null)
            StatusLine("构建", if (BuildConfig.DEBUG) "debug" else "release", null)
            StatusLine("离线运行时", if (BuildConfig.BUNDLED_RUNTIME) "已内置（AstrBot/NapCat/rootfs/桌面）" else "未内置", BuildConfig.BUNDLED_RUNTIME)
            Text("本应用为本地运行管理器，AstrBot、NapCat、Ubuntu、PRoot、Linux QQ 等组件保留各自许可与商标；Linux QQ 不随 APK 分发。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        ManagerSection("许可证与第三方声明") {
            ManagerActionButton("查看 LICENSE (MIT)", {
                title = "LICENSE"
                text = runCatching { context.assets.open("legal/LICENSE").bufferedReader().use { it.readText() } }.getOrDefault("无法读取 LICENSE")
            }, Modifier.fillMaxWidth(), ActionTone.NEUTRAL)
            ManagerActionButton("查看 NOTICE（第三方组件）", {
                title = "NOTICE"
                text = runCatching { context.assets.open("legal/NOTICE").bufferedReader().use { it.readText() } }.getOrDefault("无法读取 NOTICE")
            }, Modifier.fillMaxWidth(), ActionTone.NEUTRAL)
        }
        ManagerSection("项目") {
            StatusLine("上游", "HERO476/astrbot-napcat-android (MIT)", null)
            ManagerActionButton("打开发布页", {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/HERO476/astrbot-napcat-android/releases")))
                }.onFailure { toast(context, "无法打开浏览器") }
            }, Modifier.fillMaxWidth(), ActionTone.NEUTRAL)
        }
    }
    text?.let { content ->
        AlertDialog(
            modifier = Modifier.widthIn(max = CompanionDialogMaxWidth),
            onDismissRequest = { text = null },
            title = { Text(title) },
            text = { Text(content, Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)) },
            confirmButton = { TouchTextButton(onClick = { text = null }) { Text("关闭") } },
        )
    }
}

// ---------------------------------------------------------------- Update

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun UpdateScreen(context: Context, repo: CompanionUpdateRepository, onMessage: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val state by CompanionUpdateRuntime.state.collectAsStateWithLifecycle()
    if (BuildConfig.APPLICATION_ID != CompanionApkUpdater.EXPECTED_PACKAGE) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            ManagerSection(context.getString(R.string.app_name)) {
                StatusLine("当前版本", "v${BuildConfig.VERSION_NAME}")
                Text("此版本独立安装。下方显示原版发布信息，原版安装包无法覆盖当前版本。",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("每天检查原版更新", Modifier.weight(1f))
                    Switch(checked = state.autoCheckEnabled,
                        onCheckedChange = { CompanionUpdateRuntime.setAutoCheckEnabled(context, it) })
                }
                ManagerActionButton(if (state.checking) "检查中…" else "检查原版更新", {
                    scope.launch { onMessage(CompanionUpdateRuntime.manualCheck(context).message) }
                }, Modifier.fillMaxWidth(), enabled = !state.checking)
                ManagerActionButton("查看 GitHub 发布页", {
                    if (!CompanionUpdateRuntime.openReleasePage(context, state.result?.releaseUrl)) onMessage("无法打开浏览器")
                }, Modifier.fillMaxWidth(), ActionTone.NEUTRAL)
            }
            state.result?.let { release ->
                ManagerSection("原版发布信息") {
                    release.latestVersion?.let { StatusLine("最新版本", versionLabel(it)) }
                    StatusLine("上次检查", formatUpdateTime(state.lastCheckedAtMillis))
                    if (release.state == "error") Text(release.message, color = MaterialTheme.colorScheme.error)
                    release.notes?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                }
            }
        }
        return
    }
    val apkState by CompanionApkUpdater.state.collectAsStateWithLifecycle()
    var accelerationEnabled by remember { mutableStateOf(CompanionApkUpdater.accelerationEnabled(context)) }
    var notificationsGranted by remember { mutableStateOf(permissionNotifications(context)) }
    val result = state.result
    val scrollState = rememberScrollState()
    val scrollRequestToken by UpdateScrollSignal.requests.collectAsStateWithLifecycle()
    val progressBringIntoView = remember { BringIntoViewRequester() }
    var progressAreaReady by remember(result?.latestVersion) { mutableStateOf(false) }
    var lastPermissionNonce by rememberSaveable { mutableStateOf(0L) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        CompanionApkUpdater.onPermissionResult(context)
    }
    fun launchPermissionChain() {
        val intents = CompanionApkUpdater.permissionSettingsIntents(context)
        val (launched, _) = attemptPermissionSettingsLaunch(PermissionFallbackPolicy.ORDER) { target ->
            val index = PermissionFallbackPolicy.ORDER.indexOf(target)
            permissionLauncher.launch(intents[index])
        }
        if (launched == null) CompanionApkUpdater.onPermissionLaunchFailed(context)
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notificationsGranted = permissionNotifications(context)
                CompanionApkUpdater.onResume(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    fun openNotificationSettings() {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { toast(context, "无法打开通知设置") }
    }
    // State-driven permission launch: the click callback never jumps to settings directly.
    LaunchedEffect(apkState.permissionPromptNonce, apkState.phase, apkState.version) {
        if (apkState.permissionPromptNonce == 0L) {
            lastPermissionNonce = 0L
        } else if (apkState.phase == ApkUpdatePhase.NEED_PERMISSION &&
            apkState.permissionPromptNonce > lastPermissionNonce
        ) {
            lastPermissionNonce = apkState.permissionPromptNonce
            // Consumed in updater scope so re-entering the page never auto-opens settings again.
            if (!CompanionApkUpdater.consumePermissionPrompt(apkState.permissionPromptNonce)) return@LaunchedEffect
            if (permissionUnknownSources(context)) {
                CompanionApkUpdater.onPermissionResult(context)
            } else {
                launchPermissionChain()
            }
        }
    }
    fun startApkUpdate(r: CompanionUpdateResult) {
        CompanionApkUpdater.requestUpdate(context, r)
    }
    // One auto-locate per explicit initiation/retry token; phase changes never re-scroll.
    LaunchedEffect(
        scrollRequestToken,
        progressAreaReady,
        result?.hasUpdate,
        result?.latestVersion,
        apkState.phase,
    ) {
        val current = result
        if (scrollRequestToken <= 0L || !progressAreaReady || current?.hasUpdate != true) return@LaunchedEffect
        val activePhase = apkState.phase in setOf(
            ApkUpdatePhase.PREPARING,
            ApkUpdatePhase.NEED_PERMISSION,
            ApkUpdatePhase.DOWNLOADING,
            ApkUpdatePhase.VERIFYING,
            ApkUpdatePhase.READY,
            ApkUpdatePhase.FAILED,
        )
        if (!activePhase) return@LaunchedEffect
        if (UpdateScrollSignal.consumeAutoScroll(scrollRequestToken)) {
            progressBringIntoView.bringIntoView()
        }
    }
    fun openGithub(r: CompanionUpdateResult?) {
        if (!CompanionUpdateRuntime.openReleasePage(context, r?.releaseUrl)) toast(context, "无法打开浏览器")
    }
    fun getNewVersion() {
        val r = result
        val decision = UpdateEntryPolicy.decide(
            hasResult = r != null,
            hasUpdate = r?.hasUpdate == true,
            state = r?.state.orEmpty(),
            downloadUrl = r?.downloadUrl.orEmpty(),
            checking = state.checking,
        )
        if (decision.action == UpdateEntryAction.DIRECT_DOWNLOAD && r != null) {
            startApkUpdate(r)
        } else {
            toast(context, decision.message)
            onMessage(decision.message)
        }
    }

    Column(
        Modifier.fillMaxSize()
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    UpdateScrollSignal.markUserScrolled()
                }
            }
            .verticalScroll(scrollState)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ManagerSection("当前版本与自动检查") {
            StatusLine("伴星", "v${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）", null)
            StatusLine("检查状态", when {
                state.checking -> "正在检查更新…"
                result == null -> "尚未检查"
                result.state == "error" -> "上次检查失败"
                result.hasUpdate -> "发现新版本 ${versionLabel(result.latestVersion)}"
                else -> "已是最新版本"
            }, result?.hasUpdate == true)
            StatusLine("上次检查时间", formatUpdateTime(state.lastCheckedAtMillis), null)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("每天自动检查更新", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    Text("默认开启；启动时后台检查，24 小时内最多自动检查一次，不阻塞界面、不重复弹窗。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(
                    checked = state.autoCheckEnabled,
                    onCheckedChange = { enabled ->
                        CompanionUpdateRuntime.setAutoCheckEnabled(context, enabled)
                        onMessage(if (enabled) "已开启每天自动检查更新" else "已关闭每天自动检查更新")
                    },
                )
            }
            if (state.checking) LinearProgressIndicator(Modifier.fillMaxWidth())
            ManagerActionButton(if (state.checking) "检查中…" else "立即检查更新", {
                scope.launch {
                    val checked = CompanionUpdateRuntime.manualCheck(context)
                    onMessage(checked.message)
                }
            }, Modifier.fillMaxWidth(), ActionTone.PRIMARY, enabled = !state.checking)
            ManagerActionButton(
                when {
                    result?.hasUpdate == true && result?.downloadUrl?.isNotBlank() == true ->
                        "下载并更新到 ${versionLabel(result?.latestVersion)}"
                    result?.hasUpdate == true -> "获取新版本（暂无可用 APK）"
                    else -> "获取新版本"
                },
                { getNewVersion() },
                Modifier.fillMaxWidth(),
                if (result?.hasUpdate == true) ActionTone.ACCENT else ActionTone.NEUTRAL,
            )
            TouchTextButton(onClick = { openGithub(result) }) { Text("前往 GitHub") }
            Text("手动检查始终可用；点击「获取新版本」会直接在当前应用内下载并校验更新包（复用系统下载、进度与未知来源授权流程），仅当 Release 无可用 APK 或下载失败时才使用「前往 GitHub」手动下载。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        ManagerSection("下载加速") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("下载加速（自动选择最快源）", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    Text("默认开启：下载前并发测速，在 GitHub 直连与公开加速镜像中选择最快源；关闭后仅 GitHub 直连。仅用于公开 Release 资产，不发送用户数据；无 SHA-256 或测速失败时自动走直连。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(
                    checked = accelerationEnabled,
                    onCheckedChange = { enabled ->
                        accelerationEnabled = enabled
                        CompanionApkUpdater.setAccelerationEnabled(context, enabled)
                        onMessage(if (enabled) "已开启下载加速（自动选择最快源）" else "已切换为仅 GitHub 直连")
                    },
                )
            }
            Text("当前策略：${if (accelerationEnabled) "下载加速（自动选择最快源）" else "仅 GitHub 直连"}。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(UpdateDownloadBackgroundPolicy.BACKGROUND_NOTE,
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        result?.let { r ->
            ManagerSection("检查结果") {
                StatusLine("状态", when (r.state) {
                    "update_available" -> "发现新版本"
                    "up_to_date" -> "已是最新"
                    else -> "检查失败"
                }, r.state == "up_to_date" || r.state == "update_available")
                r.latestVersion?.let { StatusLine("最新版本", versionLabel(it), null) }
                r.latestName?.let { StatusLine("Release 名称", it, null) }
                if (r.hasUpdate) {
                    StatusLine(
                        "更新包大小",
                        when {
                            r.downloadSize > 0L -> CompanionApkUpdater.formatBytes(r.downloadSize)
                            r.downloadUrl.isNotBlank() -> "未知大小"
                            else -> "未找到 arm64-v8a 安装包"
                        },
                        r.downloadUrl.isNotBlank(),
                    )
                    r.downloadName.takeIf { it.isNotBlank() }?.let { StatusLine("安装包文件", it, null) }
                    val patchOffered = r.patchUrl.isNotBlank() && r.patchAssetName.isNotBlank() && r.patchSize > 0L &&
                        UpdateMultiSourcePolicy.isValidExpectedSha256(r.patchSha256) &&
                        r.patchTargetSha256.trim().equals(r.expectedSha256.trim(), ignoreCase = true)
                    StatusLine(
                        "增量更新",
                        if (patchOffered) {
                            "增量更新约 ${CompanionApkUpdater.formatBytes(r.patchSize)} / 完整更新 ${CompanionApkUpdater.formatBytes(r.downloadSize)}"
                        } else {
                            "增量更新不可用（补丁不可用） / 完整更新 ${CompanionApkUpdater.formatBytes(r.downloadSize)}"
                        },
                        patchOffered,
                    )
                    if (UpdateMultiSourcePolicy.isValidExpectedSha256(r.expectedSha256)) {
                        StatusLine(
                            "SHA-256 校验",
                            "Release 校验值已提供（API digest / Release .sha256 资产已提供，${r.expectedSha256.trim().take(12)}…）",
                            true,
                        )
                    } else {
                        StatusLine(
                            "SHA-256 校验",
                            "SHA-256 缺失或格式非法（需 64 位十六进制，Release API digest / .sha256 或内置校验清单），将拒绝下载",
                            false,
                        )
                    }
                }
                r.checkedAtMillis.takeIf { it > 0L }?.let { StatusLine("结果时间", formatUpdateTime(it), null) }
                if (r.rateLimited) StatusLine("限流", "GitHub API 已限流，请稍后重试或点击「前往 GitHub」打开发布页", false)
                Text(r.message, style = MaterialTheme.typography.bodyMedium,
                    color = if (r.state == "error") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                r.notes?.takeIf { it.isNotBlank() }?.let { notes ->
                    Text("更新说明", style = MaterialTheme.typography.titleSmall)
                    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer) {
                        Text(notes, Modifier.fillMaxWidth().heightIn(max = 260.dp).verticalScroll(rememberScrollState()).padding(10.dp),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                Column(
                    Modifier.fillMaxWidth()
                        .bringIntoViewRequester(progressBringIntoView)
                        .onGloballyPositioned { coordinates ->
                            if (coordinates.size.width > 0 && coordinates.size.height > 0) progressAreaReady = true
                        },
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                if (r.hasUpdate) {
                    val versionText = versionLabel(r.latestVersion)
                    val activeState = apkState.takeIf { it.version == r.latestVersion.orEmpty().trim() } ?: ApkUpdateState()
                    if (activeState.deltaFallbackReason.isNotBlank()) {
                        StatusLine("增量回退", "${activeState.deltaFallbackReason}，已自动改用完整更新包", false)
                    }
                    if (activeState.deltaLowMemoryDevice && activeState.deltaActive) {
                        StatusLine("设备内存", "低内存设备：增量合成采用流式低内存模式", null)
                    }
                    if (r.downloadUrl.isBlank()) {
                        Text("该 Release 未找到 arm64-v8a APK 资产，请前往 GitHub 发布页手动下载。",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        ManagerActionButton("前往 GitHub", { openGithub(r) }, Modifier.fillMaxWidth(), ActionTone.NEUTRAL)
                    } else {
                        when (activeState.phase) {
                            ApkUpdatePhase.IDLE -> {
                                ManagerActionButton("立即更新到 $versionText", { startApkUpdate(r) },
                                    Modifier.fillMaxWidth(), ActionTone.PRIMARY)
                            }
                            ApkUpdatePhase.PREPARING -> {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                                Text(activeState.message.ifBlank { "正在准备更新…" },
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            ApkUpdatePhase.NEED_PERMISSION -> {
                                val granted = activeState.permissionGranted || permissionUnknownSources(context)
                                val hint = activeState.permissionHint.ifBlank { activeState.message }
                                val buttons = ApkUpdateUiPolicy.permissionButtons(
                                    ApkUpdatePhase.NEED_PERMISSION.name, granted, activeState.version.isNotBlank(),
                                )
                                Text(hint.ifBlank { "需要允许「伴星」安装未知应用，授权后将开始下载。" },
                                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                                if (activeState.permissionHint.isNotBlank()) {
                                    Text("完成后返回本页会自动继续；若未自动继续，请点击「继续下载」。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                    if (buttons?.showContinue == true) {
                                        ManagerActionButton("继续下载", { CompanionApkUpdater.continuePendingUpdate(context) },
                                            Modifier.weight(1f), if (buttons.continueEnabled) ActionTone.PRIMARY else ActionTone.NEUTRAL,
                                            enabled = buttons.continueEnabled)
                                    }
                                    if (buttons?.showAuthorize == true) {
                                        ManagerActionButton("前往授权", { CompanionApkUpdater.requestPermissionPrompt(context) },
                                            Modifier.weight(1f), if (buttons.authorizePrimary) ActionTone.ACCENT else ActionTone.NEUTRAL)
                                    }
                                }
                            }
                            ApkUpdatePhase.DOWNLOADING -> {
                                val total = activeState.totalBytes.coerceAtLeast(r.downloadSize)
                                val downloaded = activeState.bytesDownloaded.coerceAtLeast(0L)
                                val waiting = activeState.waitingNetwork || activeState.paused
                                val statusText = activeState.message.ifBlank {
                                    if (activeState.paused) "已暂停，等待网络恢复…" else if (activeState.waitingNetwork) "等待网络连接…" else "正在下载更新包…"
                                }
                                if (activeState.deltaActive || activeState.deltaStageLabel.isNotBlank()) {
                                    StatusLine("当前阶段", activeState.deltaStageLabel.ifBlank { "下载补丁" }, null)
                                }
                                StatusLine("下载源", (activeState.sourceLabel.ifBlank { "GitHub 直连" }) + if (activeState.deltaActive) " · 增量补丁" else "", null)
                                if (activeState.sourceNotice.isNotBlank()) {
                                    StatusLine("源切换/校验", activeState.sourceNotice, false)
                                }
                                if (waiting) {
                                    StatusLine("下载状态", statusText, false)
                                } else {
                                    StatusLine("下载速度", CompanionApkUpdater.formatSpeed(activeState.speedBytesPerSec), null)
                                }
                                Text(statusText, style = MaterialTheme.typography.bodySmall,
                                    color = if (waiting) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                                val progressPrefix = if (waiting) "已下载" else "正在下载"
                                if (total > 0L) {
                                    val fraction = (downloaded.toDouble() / total.toDouble()).coerceIn(0.0, 1.0).toFloat()
                                    LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                                    val percent = ((downloaded * 100L) / total).coerceIn(0L, 100L)
                                    Text("$progressPrefix：${CompanionApkUpdater.formatBytes(downloaded)} / ${CompanionApkUpdater.formatBytes(total)}（$percent%）",
                                        style = MaterialTheme.typography.bodySmall)
                                } else {
                                    LinearProgressIndicator(Modifier.fillMaxWidth())
                                    Text("$progressPrefix：${CompanionApkUpdater.formatBytes(downloaded)}",
                                        style = MaterialTheme.typography.bodySmall)
                                }
                                val notificationHint = UpdateDownloadBackgroundPolicy.notificationHint(notificationsGranted)
                                if (notificationHint != null) {
                                    Text(notificationHint,
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                                    ManagerActionButton("去授权通知", { openNotificationSettings() },
                                        Modifier.fillMaxWidth(), ActionTone.NEUTRAL)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                    ManagerActionButton("取消下载", {
                                        CompanionApkUpdater.cancelDownload(context)
                                        onMessage("已取消下载")
                                    }, Modifier.weight(1f), ActionTone.STOP)
                                    ManagerActionButton("前往 GitHub", { openGithub(r) }, Modifier.weight(1f), ActionTone.NEUTRAL)
                                }
                            }
                            ApkUpdatePhase.VERIFYING -> {
                                if (activeState.deltaActive) {
                                    StatusLine("当前阶段", activeState.deltaStageLabel.ifBlank { "合成" }, null)
                                    if (activeState.deltaStageLabel == "合成" && activeState.totalBytes > 0L) {
                                        val fraction = (activeState.bytesDownloaded.toDouble() / activeState.totalBytes.toDouble()).coerceIn(0.0, 1.0).toFloat()
                                        LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                                        val percent = ((activeState.bytesDownloaded * 100L) / activeState.totalBytes).coerceIn(0L, 100L)
                                        Text("合成进度：${CompanionApkUpdater.formatBytes(activeState.bytesDownloaded)} / ${CompanionApkUpdater.formatBytes(activeState.totalBytes)}（$percent%）",
                                            style = MaterialTheme.typography.bodySmall)
                                    } else {
                                        LinearProgressIndicator(Modifier.fillMaxWidth())
                                    }
                                } else {
                                    LinearProgressIndicator(Modifier.fillMaxWidth())
                                }
                                Text(activeState.message.ifBlank { "正在校验 SHA-256、包名、版本与签名…" },
                                    style = MaterialTheme.typography.bodySmall)
                                if (activeState.expectedSha256Source.isNotBlank()) {
                                    Text("校验来源：${activeState.expectedSha256Source}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            ApkUpdatePhase.READY -> {
                                val sizeText = if (activeState.packageSize > 0L) "（${CompanionApkUpdater.formatBytes(activeState.packageSize)}）" else ""
                                if (activeState.deltaActive || activeState.deltaStageLabel.isNotBlank()) {
                                    StatusLine("当前阶段", activeState.deltaStageLabel.ifBlank { "安装" }, null)
                                }
                                Text("安装包已通过包名、版本、签名校验$sizeText；点击「立即安装」后由系统安装器再次确认，不会静默安装。",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                    ManagerActionButton("立即安装", { CompanionApkUpdater.install(context) },
                                        Modifier.weight(1f), ActionTone.PRIMARY)
                                    ManagerActionButton("前往 GitHub", { openGithub(r) }, Modifier.weight(1f), ActionTone.NEUTRAL)
                                }
                            }
                            ApkUpdatePhase.FAILED -> {
                                Text(activeState.error.ifBlank { activeState.message.ifBlank { "更新失败" } },
                                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                    ManagerActionButton("重试下载", { startApkUpdate(r) },
                                        Modifier.weight(1f), ActionTone.PRIMARY)
                                    ManagerActionButton("前往 GitHub", { openGithub(r) }, Modifier.weight(1f), ActionTone.NEUTRAL)
                                }
                            }
                        }
                    }
                    Text("更新包仅在点击「下载并更新」或「立即更新」后下载；安装前会校验包名、versionCode 与签名，必须由你确认后才会调起系统安装器，不会静默安装。下载失败可重试，或使用「前往 GitHub」手动下载。增量更新在空间不足、补丁不可用或校验失败时会自动回退完整更新包，绝不安装未校验文件。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                }
            }
        }
    }
}
