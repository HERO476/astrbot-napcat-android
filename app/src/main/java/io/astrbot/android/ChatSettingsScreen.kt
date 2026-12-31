package io.astrbot.android

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.astrbot.android.core.ChatKind
import io.astrbot.android.core.ChatSessionItem
import io.astrbot.android.core.ChatSessionListMerger
import io.astrbot.android.core.GroupParticipationRule
import io.astrbot.android.core.GroupReplyMode
import io.astrbot.android.core.ServiceId
import io.astrbot.android.runtime.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class SessionEditValues(
    val sessionEnabled: Boolean,
    val llmEnabled: Boolean,
    val personaId: String?,
    val providerId: String?,
    val customName: String,
    val groupRule: GroupParticipationRule,
)

@Composable
private fun SelectorRow(
    label: String,
    selectedText: String,
    options: List<Pair<String?, String>>,
    onSelected: (String?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
            Text("$label：$selectedText", maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (value, text) ->
                DropdownMenuItem(text = { Text(text) }, onClick = {
                    expanded = false
                    onSelected(value)
                })
            }
        }
    }
}

@Composable
private fun ChoiceDialog(
    title: String,
    options: List<Pair<String?, String>>,
    onDismiss: () -> Unit,
    onSelect: (String?) -> Unit,
) {
    AlertDialog(
        modifier = Modifier.widthIn(max = CompanionDialogMaxWidth),
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                options.forEach { (value, label) ->
                    Row(
                        Modifier.fillMaxWidth().clickable { onSelect(value) }.padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(label, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun SessionEditDialog(
    item: ChatSessionItem,
    personas: List<String>,
    providers: List<ProviderOption>,
    initialGroupRule: GroupParticipationRule,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSave: (SessionEditValues) -> Unit,
) {
    var sessionEnabled by remember(item.umo) { mutableStateOf(item.sessionEnabled) }
    var llmEnabled by remember(item.umo) { mutableStateOf(item.llmEnabled) }
    var personaId by remember(item.umo) { mutableStateOf(item.personaId) }
    var providerId by remember(item.umo) { mutableStateOf(item.chatProviderId) }
    var remark by remember(item.umo) { mutableStateOf(item.customName) }
    var groupMode by remember(item.umo) { mutableStateOf(initialGroupRule.mode) }
    var hourlyLimit by remember(item.umo) { mutableStateOf(initialGroupRule.hourlyLimit) }
    var cooldown by remember(item.umo) { mutableStateOf(initialGroupRule.cooldownSeconds) }
    AlertDialog(
        modifier = Modifier.widthIn(max = CompanionDialogMaxWidth),
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("会话设置 · ${item.kind.label}") },
        text = {
            Column(
                Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(item.label, style = MaterialTheme.typography.titleSmall)
                Text(item.umo, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    if (item.hasHistory) "已有聊天历史" else "暂无聊天历史（默认启用、跟随全局；保存后新消息生效）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("会话启用", Modifier.weight(1f))
                    Switch(checked = sessionEnabled, onCheckedChange = { sessionEnabled = it }, enabled = !busy)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("回复开关（LLM 回复启用）", Modifier.weight(1f))
                    Switch(checked = llmEnabled, onCheckedChange = { llmEnabled = it }, enabled = !busy)
                }
                SelectorRow(
                    "人格",
                    personaId ?: "跟随全局",
                    listOf<Pair<String?, String>>(null to "跟随全局") + personas.map { it to it },
                ) { personaId = it }
                SelectorRow(
                    "聊天模型",
                    providers.firstOrNull { it.id == providerId }?.label ?: "跟随全局",
                    listOf<Pair<String?, String>>(null to "跟随全局") + providers.map { it.id to it.label },
                ) { providerId = it }
                OutlinedTextField(
                    value = remark,
                    onValueChange = { remark = it.take(120) },
                    label = { Text("备注名（仅本 App 显示）") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (item.kind == ChatKind.GROUP) {
                    HorizontalDivider()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("智能参与（免@，先判断再回复）", style = MaterialTheme.typography.bodyMedium)
                            Text("默认开启。先判断是否该接话；冷清群（最近 15 分钟人类文本消息不超过 5 条）必回，判断超时、解析失败或调用异常时只要 provider 可用也会兜底回复，仅无可用 provider/Key 时沉默；非冷清才按判断结果决定；空消息、纯图片/纯表情跳过。", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(
                            checked = groupMode == GroupReplyMode.SMART,
                            onCheckedChange = { groupMode = if (it) GroupReplyMode.SMART else GroupReplyMode.MENTION_ONLY },
                            enabled = !busy,
                        )
                    }
                    SelectorRow(
                        "回复冷却（兜底）",
                        GroupParticipationRule.cooldownLabel(cooldown),
                        GroupParticipationRule.COOLDOWN_OPTIONS.map { it.toString() to GroupParticipationRule.cooldownLabel(it) },
                    ) { value -> cooldown = value?.toIntOrNull() ?: 0 }
                    SelectorRow(
                        "每小时上限（兜底）",
                        GroupParticipationRule.hourlyLabel(hourlyLimit),
                        GroupParticipationRule.HOURLY_OPTIONS.map { it.toString() to GroupParticipationRule.hourlyLabel(it) },
                    ) { value -> hourlyLimit = value?.toIntOrNull() ?: GroupParticipationRule.DEFAULT_HOURLY_LIMIT }
                    Text("本上限只防失控；每小时上限为软上限，超过后会更谨慎、思考更强、回复间隔更长，但仍会回复，不作为沉默理由。判断通过且未触发冷却才回复；冷清时必回并豁免冷却；不主动发起话题/问候/续聊。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("保存即时生效（会话服务、人格、模型由 AstrBot API 热更新；群聊智能参与由插件即时读取）。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("独立记忆：记忆按 UMO 严格隔离，私聊只带该好友历史，群聊只带当前群上下文，不读取或引用其他群/好友私聊内容；清空记忆入口在列表中，确认后仅删除该会话。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TouchTextButton(enabled = !busy, onClick = {
                onSave(SessionEditValues(sessionEnabled, llmEnabled, personaId, providerId, remark, GroupParticipationRule(groupMode, hourlyLimit, cooldown)))
            }) { Text(if (busy) "保存中…" else "保存") }
        },
        dismissButton = { TouchTextButton(onClick = onDismiss, enabled = !busy) { Text("取消") } },
    )
}

@Composable
internal fun ChatSettingsScreen(
    context: android.content.Context,
    manager: ManagerState,
    napcat: NapCatState,
    kind: ChatKind,
    onTakeover: () -> Unit,
    onMessage: (String) -> Unit,
) {
    val isGroup = kind == ChatKind.GROUP
    val pageTitle = if (isGroup) "群聊设置" else "好友私聊设置"
    val scope = rememberCoroutineScope()
    val repo = remember { ChatSettingsRepository(context) }
    val origin = manager.webUis[ServiceId.ASTRBOT]?.endpoint?.origin
    val nonce = manager.platformObservationNonce
    val client = remember(origin, nonce) {
        origin?.let { address ->
            PlatformDashboardClient(address) {
                val latest = RuntimeStore.state.value
                latest.services[ServiceId.ASTRBOT]?.canOpenWebUi == true &&
                    latest.platformObservationNonce == nonce &&
                    latest.webUis[ServiceId.ASTRBOT]?.endpoint?.origin == address
            }
        }
    }
    DisposableEffect(client) { onDispose { client?.close() } }
    val astrBotReady = manager.services[ServiceId.ASTRBOT]?.canOpenWebUi == true
    val qqLoggedIn = !napcat.onlineUin.isNullOrBlank()
    val canEdit = astrBotReady && qqLoggedIn && client != null
    var catalog by remember(kind) { mutableStateOf<ChatSettingsCatalog?>(null) }
    var busy by remember(kind) { mutableStateOf(false) }
    var error by remember(kind) { mutableStateOf<String?>(null) }
    var notice by remember(kind) { mutableStateOf<String?>(null) }
    var query by rememberSaveable(kind) { mutableStateOf("") }
    var batchRemark by rememberSaveable(kind) { mutableStateOf("") }
    var selected by remember(kind) { mutableStateOf(setOf<String>()) }
    var editing by remember(kind) { mutableStateOf<ChatSessionItem?>(null) }
    var clearTarget by remember(kind) { mutableStateOf<ChatSessionItem?>(null) }
    var confirmBatchClear by remember(kind) { mutableStateOf(false) }
    var batchChoiceTitle by remember(kind) { mutableStateOf<String?>(null) }
    var batchChoiceKind by remember(kind) { mutableStateOf<String?>(null) }
    var pendingBatchChoices by remember(kind) { mutableStateOf<List<Pair<String?, String>>>(emptyList()) }

    val allItems = catalog?.items.orEmpty()
    val kindItems = allItems.filter { it.kind == kind }
    val visible = ChatSessionListMerger.filter(kindItems, kind, query)
    val loadCatalog: suspend () -> ChatSettingsCatalog = {
        val activeClient = client ?: error("AstrBot 接口不可用")
        val secret = withContext(Dispatchers.IO) { AstrBotLocalSession.secret(context, nonce) }
            ?: error("本地会话已失效，请重新启动 AstrBot")
        activeClient.connectLocal(secret)
        val contacts = withContext(Dispatchers.IO) {
            runCatching { NapCatRepository(context).contacts().getOrDefault(emptyList()) }.getOrDefault(emptyList())
        }
        repo.loadCatalog(activeClient, contacts)
    }
    fun refresh() {
        if (busy || !canEdit) return
        scope.launch {
            busy = true
            error = null
            try {
                val loaded = loadCatalog()
                catalog = loaded
                val valid = loaded.items.map { it.umo }.toSet()
                selected = selected.intersect(valid)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                error = e.message ?: "加载聊天设置失败"
            } finally {
                busy = false
            }
        }
    }
    LaunchedEffect(origin, nonce, canEdit) {
        if (canEdit) refresh()
    }

    val filters: @Composable () -> Unit = {
        ManagerSection(pageTitle) {
            if (!canEdit) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ManagerGlyph(if (isGroup) R.drawable.ic_tasks else R.drawable.ic_chat_private)
                    Text(
                        when {
                            !astrBotReady -> "启动 AstrBot 并登录 QQ 后，即可管理会话。"
                            !qqLoggedIn -> "请先扫码登录 QQ，登录后会自动加载会话。"
                            else -> "正在等待 AstrBot 本地接口就绪。"
                        },
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                ManagerActionButton("前往 QQ 扫码接管", onTakeover, Modifier.fillMaxWidth(), ActionTone.PRIMARY)
            } else {
                Text(
                    if (isGroup) {
                        "仅管理群聊会话。仅在 AstrBot 运行且 QQ 已登录时可编辑。列表合并 NapCat 群与 AstrBot 已知会话（按 UMO 去重），无历史记录的群也会显示并默认启用、跟随全局。"
                    } else {
                        "仅管理好友私聊会话。仅在 AstrBot 运行且 QQ 已登录时可编辑。列表合并 NapCat 好友与 AstrBot 已知会话（按 UMO 去重），无历史记录的好友也会显示并默认启用、跟随全局。"
                    },
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    ManagerActionButton("刷新", { refresh() }, Modifier.weight(1f), ActionTone.NEUTRAL, enabled = !busy)
                    ManagerActionButton("清除选择", { selected = emptySet() }, Modifier.weight(1f), ActionTone.NEUTRAL, enabled = !busy && selected.isNotEmpty())
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { ManagerNotice("加载失败", it, true) { error = null } }
            }
            notice?.let { ManagerNotice("结果", it, false) { notice = null } }
        }

        if (canEdit) {
            ManagerSection(if (isGroup) "筛选与批量（群聊）" else "筛选与批量（好友私聊）") {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it.take(120) },
                    label = {
                        Text(
                            if (isGroup) "搜索备注名 / 群名 / 群号 / UMO"
                            else "搜索备注名 / 好友昵称 / QQ 号 / UMO",
                        )
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ManagerActionButton("选中当前列表", { selected = visible.map { it.umo }.toSet() }, Modifier, ActionTone.NEUTRAL, enabled = !busy && visible.isNotEmpty())
                    ManagerActionButton("选中全部", { selected = kindItems.map { it.umo }.toSet() }, Modifier, ActionTone.NEUTRAL, enabled = !busy && kindItems.isNotEmpty())
                }
                Text("已选择 ${selected.size} 个${if (isGroup) "群聊" else "好友私聊"}会话", style = MaterialTheme.typography.bodySmall)
                fun runBatch(label: String, block: suspend (ChatSettingsCatalog) -> BatchOutcome) {
                    if (busy || selected.isEmpty()) return
                    scope.launch {
                        busy = true
                        error = null
                        try {
                            val outcome = block(catalog ?: loadCatalog())
                            notice = outcome.summary(label)
                            val loaded = loadCatalog()
                            catalog = loaded
                            selected = selected.intersect(loaded.items.map { it.umo }.toSet())
                        } catch (c: CancellationException) {
                            throw c
                        } catch (e: Exception) {
                            error = e.message ?: "$label 失败"
                        } finally {
                            busy = false
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    ManagerActionButton("批量启用会话", {
                        runBatch("批量启用会话") { repo.batchService(client!!, selected.toList(), sessionEnabled = true) }
                    }, Modifier.weight(1f), ActionTone.PRIMARY, enabled = !busy && selected.isNotEmpty())
                    ManagerActionButton("批量停用会话", {
                        runBatch("批量停用会话") { repo.batchService(client!!, selected.toList(), sessionEnabled = false) }
                    }, Modifier.weight(1f), ActionTone.STOP, enabled = !busy && selected.isNotEmpty())
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    ManagerActionButton("批量启用 LLM", {
                        runBatch("批量启用 LLM") { repo.batchService(client!!, selected.toList(), llmEnabled = true) }
                    }, Modifier.weight(1f), ActionTone.PRIMARY, enabled = !busy && selected.isNotEmpty())
                    ManagerActionButton("批量停用 LLM", {
                        runBatch("批量停用 LLM") { repo.batchService(client!!, selected.toList(), llmEnabled = false) }
                    }, Modifier.weight(1f), ActionTone.STOP, enabled = !busy && selected.isNotEmpty())
                }
                OutlinedTextField(
                    value = batchRemark,
                    onValueChange = { batchRemark = it.take(120) },
                    label = { Text("批量备注名（留空=清除所选会话备注）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                ManagerActionButton("批量设置备注", {
                    runBatch("批量设置备注") { repo.batchCustomName(client!!, selected.toList(), batchRemark) }
                }, Modifier.fillMaxWidth(), ActionTone.NEUTRAL, enabled = !busy && selected.isNotEmpty())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    ManagerActionButton("批量设置人格", {
                        pendingBatchChoices = listOf<Pair<String?, String>>(null to "跟随全局") +
                            (catalog?.personas ?: emptyList()).map { it to it }
                        batchChoiceKind = "persona"
                        batchChoiceTitle = "批量设置人格"
                    }, Modifier.weight(1f), ActionTone.NEUTRAL, enabled = !busy && selected.isNotEmpty())
                    ManagerActionButton("批量设置模型", {
                        pendingBatchChoices = listOf<Pair<String?, String>>(null to "跟随全局") +
                            (catalog?.providers ?: emptyList()).map { it.id to it.label }
                        batchChoiceKind = "provider"
                        batchChoiceTitle = "批量设置聊天模型"
                    }, Modifier.weight(1f), ActionTone.NEUTRAL, enabled = !busy && selected.isNotEmpty())
                }
                if (isGroup) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        ManagerActionButton("批量智能参与开", {
                            val groupUmos = catalog?.items?.filter { it.umo in selected && it.kind == ChatKind.GROUP }?.map { it.umo }.orEmpty()
                            if (groupUmos.isEmpty()) notice = "请选择群聊会话" else {
                                val outcome = repo.batchGroupRules(groupUmos, mode = GroupReplyMode.SMART)
                                notice = outcome.summary("批量开启智能参与")
                                catalog = catalog?.let { c -> c.copy(groupRules = repo.groupRules()) }
                            }
                        }, Modifier.weight(1f), ActionTone.PRIMARY, enabled = !busy && selected.isNotEmpty())
                        ManagerActionButton("批量仅@回复", {
                            val groupUmos = catalog?.items?.filter { it.umo in selected && it.kind == ChatKind.GROUP }?.map { it.umo }.orEmpty()
                            if (groupUmos.isEmpty()) notice = "请选择群聊会话" else {
                                val outcome = repo.batchGroupRules(groupUmos, mode = GroupReplyMode.MENTION_ONLY)
                                notice = outcome.summary("批量关闭智能参与")
                                catalog = catalog?.let { c -> c.copy(groupRules = repo.groupRules()) }
                            }
                        }, Modifier.weight(1f), ActionTone.NEUTRAL, enabled = !busy && selected.isNotEmpty())
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        ManagerActionButton("批量冷却", {
                            pendingBatchChoices = GroupParticipationRule.COOLDOWN_OPTIONS.map { it.toString() to GroupParticipationRule.cooldownLabel(it) }
                            batchChoiceKind = "cooldown"
                            batchChoiceTitle = "批量设置群聊回复冷却（兜底）"
                        }, Modifier.weight(1f), ActionTone.NEUTRAL, enabled = !busy && selected.isNotEmpty())
                        ManagerActionButton("批量每小时上限", {
                            pendingBatchChoices = GroupParticipationRule.HOURLY_OPTIONS.map { it.toString() to GroupParticipationRule.hourlyLabel(it) }
                            batchChoiceKind = "hourly"
                            batchChoiceTitle = "批量设置群聊每小时上限（兜底）"
                        }, Modifier.weight(1f), ActionTone.NEUTRAL, enabled = !busy && selected.isNotEmpty())
                    }
                }
                ManagerActionButton("批量清空所选聊天记忆", { confirmBatchClear = true },
                    Modifier.fillMaxWidth(), ActionTone.STOP, enabled = !busy && selected.isNotEmpty())
            }
        }
    }
    val sessions: @Composable () -> Unit = {
        if (canEdit) {
            ManagerSection(if (isGroup) "群会话列表" else "好友会话列表") {
                if (catalog == null) {
                    Text(if (busy) "正在加载会话…" else "点击刷新加载会话列表", style = MaterialTheme.typography.bodySmall)
                } else {
                    if (kindItems.isEmpty()) {
                        Text(if (isGroup) "暂无群聊会话" else "暂无好友私聊会话", style = MaterialTheme.typography.bodySmall)
                    } else if (visible.isEmpty()) {
                        Text("没有符合条件的会话", style = MaterialTheme.typography.bodySmall)
                    }
                    visible.forEach { item ->
                        val rule = catalog?.groupRules?.get(item.umo) ?: GroupParticipationRule()
                        HorizontalDivider()
                        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.Top) {
                            Checkbox(
                                checked = item.umo in selected,
                                onCheckedChange = { checked ->
                                    selected = if (checked) selected + item.umo else selected - item.umo
                                },
                                enabled = !busy,
                            )
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(item.kind.label, style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary)
                                    Spacer(Modifier.width(6.dp))
                                    Text(item.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Text(item.umo + if (item.hasHistory) " · 有历史" else " · 无历史",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "会话 ${if (item.sessionEnabled) "启用" else "停用"} · LLM ${if (item.llmEnabled) "启用" else "停用"} · 人格 ${item.personaId ?: "跟随全局"} · 模型 ${item.chatProviderId ?: "跟随全局"}" +
                                        if (item.kind == ChatKind.GROUP) " · ${rule.mode.label} · ${GroupParticipationRule.hourlyLabel(rule.hourlyLimit)} · ${GroupParticipationRule.cooldownLabel(rule.cooldownSeconds)}" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text("独立记忆（按 UMO 隔离${if (item.kind == ChatKind.GROUP) "，群内共享" else ""}）",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary)
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                TouchTextButton(onClick = { editing = item }, enabled = !busy) { Text("设置") }
                                TouchTextButton(onClick = { clearTarget = item }, enabled = !busy) {
                                    Text("清空记忆", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }
        } else if (LocalStarWindow.current.tablet) {
            ManagerSection("连接状态") {
                StatusLine("AstrBot", if (astrBotReady) "已就绪" else "等待启动", astrBotReady)
                StatusLine("QQ 账号", if (qqLoggedIn) "已登录" else "等待扫码", qqLoggedIn)
                StatusLine("本地接口", if (client != null && astrBotReady) "可用" else "等待连接",
                    astrBotReady && client != null)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text(if (isGroup) "连接后可搜索群聊，设置参与方式、每小时上限和冷却时间。"
                    else "连接后可按好友设置回复开关、人格、模型与独立记忆。",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    val gap = Arrangement.spacedBy(14.dp)
    if (LocalStarWindow.current.twoPanes) {
        Row(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.weight(.45f).fillMaxHeight().verticalScroll(rememberScrollState()),
                verticalArrangement = gap) { filters() }
            Column(Modifier.weight(.55f).fillMaxHeight().verticalScroll(rememberScrollState()),
                verticalArrangement = gap) { sessions() }
        }
    } else {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = gap) {
            filters()
            sessions()
        }
    }

    editing?.let { item ->
        val groupRule = catalog?.groupRules?.get(item.umo) ?: repo.groupRule(item.umo)
        SessionEditDialog(
            item = item,
            personas = catalog?.personas ?: emptyList(),
            providers = catalog?.providers ?: emptyList(),
            initialGroupRule = groupRule,
            busy = busy,
            onDismiss = { if (!busy) editing = null },
            onSave = { values ->
                if (!busy && client != null) {
                    scope.launch {
                        busy = true
                        error = null
                        try {
                            repo.saveSingle(client, item, values.sessionEnabled, values.llmEnabled,
                                values.personaId, values.providerId, values.customName, values.groupRule)
                            val loaded = loadCatalog()
                            catalog = loaded
                            editing = null
                            notice = "已保存：${item.label}（即时生效）"
                            onMessage("已保存会话设置")
                        } catch (c: CancellationException) {
                            throw c
                        } catch (e: Exception) {
                            error = e.message ?: "保存失败"
                            editing = null
                        } finally {
                            busy = false
                        }
                    }
                }
            },
        )
    }
    clearTarget?.let { item ->
        AlertDialog(
            modifier = Modifier.widthIn(max = CompanionDialogMaxWidth),
            onDismissRequest = { if (!busy) clearTarget = null },
            title = { Text("清空该聊天记忆") },
            text = {
                Text("将删除 ${item.label}（${item.umo}）在 AstrBot 中的全部对话历史；\n" +
                    "仅影响该 UMO，不影响其他私聊/群聊/好友记忆，清空后不可恢复。")
            },
            confirmButton = {
                TouchTextButton(enabled = !busy && client != null, onClick = {
                    val active = client
                    if (!busy && active != null) {
                        scope.launch {
                            busy = true
                            error = null
                            try {
                                val cleared = repo.clearConversation(active, item.umo)
                                notice = "已清空 ${item.label} 的记忆（删除 $cleared 条会话）"
                                catalog = loadCatalog()
                                clearTarget = null
                            } catch (c: CancellationException) {
                                throw c
                            } catch (e: Exception) {
                                error = e.message ?: "清空聊天记忆失败"
                                clearTarget = null
                            } finally {
                                busy = false
                            }
                        }
                    }
                }) { Text("确认清空", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TouchTextButton(onClick = { clearTarget = null }, enabled = !busy) { Text("取消") } },
        )
    }
    if (confirmBatchClear) {
        AlertDialog(
            modifier = Modifier.widthIn(max = CompanionDialogMaxWidth),
            onDismissRequest = { if (!busy) confirmBatchClear = false },
            title = { Text("批量清空所选聊天记忆") },
            text = {
                Text("将删除已选的 ${selected.size} 个会话（私聊/群聊）在 AstrBot 中的全部对话历史；\n" +
                    "只影响所选 UMO，不影响其他会话或好友记忆，清空后不可恢复。")
            },
            confirmButton = {
                TouchTextButton(enabled = !busy && client != null && selected.isNotEmpty(), onClick = {
                    val active = client
                    if (!busy && active != null) {
                        confirmBatchClear = false
                        scope.launch {
                            busy = true
                            error = null
                            try {
                                val outcome = repo.batchClearMemory(active, selected.toList())
                                notice = outcome.summary("批量清空聊天记忆")
                                catalog = loadCatalog()
                            } catch (c: CancellationException) {
                                throw c
                            } catch (e: Exception) {
                                error = e.message ?: "批量清空聊天记忆失败"
                            } finally {
                                busy = false
                            }
                        }
                    }
                }) { Text("确认清空", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TouchTextButton(onClick = { confirmBatchClear = false }, enabled = !busy) { Text("取消") } },
        )
    }
    val pending = batchChoiceTitle
    if (pending != null) {
        ChoiceDialog(
            title = pending,
            options = pendingBatchChoices,
            onDismiss = { batchChoiceTitle = null },
            onSelect = { value ->
                val kind = batchChoiceKind
                batchChoiceTitle = null
                batchChoiceKind = null
                val intValue = value?.toIntOrNull()
                val groupUmos = catalog?.items?.filter { it.umo in selected && it.kind == ChatKind.GROUP }?.map { it.umo }.orEmpty()
                if (!busy && client != null) {
                    when (kind) {
                        "persona" -> scope.launch {
                            busy = true; error = null
                            try {
                                val outcome = repo.batchPersona(client, selected.toList(), value)
                                notice = outcome.summary("批量设置人格")
                                catalog = loadCatalog()
                            } catch (c: CancellationException) { throw c }
                            catch (e: Exception) { error = e.message ?: "批量设置人格失败" }
                            finally { busy = false }
                        }
                        "provider" -> scope.launch {
                            busy = true; error = null
                            try {
                                val outcome = repo.batchProvider(client, selected.toList(), value)
                                notice = outcome.summary("批量设置聊天模型")
                                catalog = loadCatalog()
                            } catch (c: CancellationException) { throw c }
                            catch (e: Exception) { error = e.message ?: "批量设置聊天模型失败" }
                            finally { busy = false }
                        }
                        "cooldown" -> {
                            if (groupUmos.isEmpty()) notice = "请选择群聊会话" else {
                                val outcome = repo.batchGroupRules(groupUmos, cooldownSeconds = intValue ?: 0)
                                notice = outcome.summary("批量设置群聊回复冷却")
                                catalog = catalog?.let { c -> c.copy(groupRules = repo.groupRules()) }
                            }
                        }
                        "hourly" -> {
                            if (groupUmos.isEmpty()) notice = "请选择群聊会话" else {
                                val outcome = repo.batchGroupRules(groupUmos, hourlyLimit = intValue ?: GroupParticipationRule.DEFAULT_HOURLY_LIMIT)
                                notice = outcome.summary("批量设置群聊每小时上限")
                                catalog = catalog?.let { c -> c.copy(groupRules = repo.groupRules()) }
                            }
                        }
                    }
                }
            },
        )
    }
}
