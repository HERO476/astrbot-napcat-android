package io.astrbot.android

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.astrbot.android.core.AccountProtectionLimits
import io.astrbot.android.core.AccountProtectionMode
import io.astrbot.android.runtime.AccountProtectionRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun AccountProtectionSettings(context: Context, onMessage: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val repo = remember { AccountProtectionRepository(context) }
    var mode by remember { mutableStateOf(AccountProtectionMode.CONSERVATIVE) }
    var limits by remember { mutableStateOf(AccountProtectionLimits.conservative()) }
    var summary by remember { mutableStateOf(repo.loadState()) }
    var guard by remember { mutableStateOf(repo.loadGuard()) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    suspend fun refreshFromRepo() {
        val loaded = withContext(Dispatchers.IO) {
            Triple(repo.loadConfig(), repo.loadState(), repo.loadGuard())
        }
        mode = loaded.first.mode
        limits = loaded.first.limits
        summary = loaded.second
        guard = loaded.third
    }

    LaunchedEffect(Unit) {
        refreshFromRepo()
        while (isActive) {
            delay(3_000)
            val state = withContext(Dispatchers.IO) { repo.loadState() }
            val guardState = withContext(Dispatchers.IO) { repo.loadGuard() }
            summary = state
            guard = guardState
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ManagerSection("账号保护（默认保守）") {
            StatusLine("当前档位", mode.label, true)
            StatusLine("今日发送", "${summary.sentToday} / ${summary.todayLimit}")
            StatusLine("分钟 / 小时", "${summary.sentMinute}/${summary.minuteLimit} · ${summary.sentHour}/${summary.hourLimit}")
            StatusLine(
                "新号模式",
                if (limits.newAccountMode) "第 ${summary.newAccountDay} 天 · 限额 ${(summary.newAccountFactor * 100).toInt()}%" else "关闭",
                null,
            )
            val cooldownText = if (guard.cooldownUntilMillis > 0L) {
                SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(guard.cooldownUntilMillis))
            } else {
                "稍后"
            }
            StatusLine(
                "账号状态",
                if (guard.abnormal) "异常（${guard.reason.ifBlank { "LOGGED_OUT" }}），已暂停发送与自动重连，冷却至 $cooldownText" else "正常",
                !guard.abnormal,
            )
            Text("标准/保守为预设档；自定义可逐项调整。发送前随机延迟、同会话最小间隔、分钟/小时/天上限均在下一条回复生效。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            AccountProtectionMode.entries.forEach { option ->
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = !busy) {
                        mode = option
                        if (option != AccountProtectionMode.CUSTOM) limits = AccountProtectionLimits.forMode(option)
                        notice = null
                    }.padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = mode == option, onClick = {
                        if (!busy) {
                            mode = option
                            if (option != AccountProtectionMode.CUSTOM) limits = AccountProtectionLimits.forMode(option)
                            notice = null
                        }
                    })
                    Spacer(Modifier.width(8.dp))
                    Text(option.label, style = MaterialTheme.typography.bodyMedium)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                ManagerActionButton(if (busy) "正在保存…" else "保存设置", {
                    if (!busy) {
                        scope.launch {
                            busy = true
                            notice = null
                            val result = runCatching {
                                withContext(Dispatchers.IO) {
                                    repo.saveConfig(mode, limits)
                                    repo.loadConfig()
                                }
                            }
                            result.onSuccess { saved ->
                                mode = saved.mode
                                limits = saved.limits
                                val latest = repo.loadState()
                                notice = "已保存：${saved.mode.label}档，今日 ${latest.sentToday}/${latest.todayLimit}"
                                onMessage("账号保护设置已保存")
                            }.onFailure {
                                notice = "保存失败：${it.message ?: it.javaClass.simpleName}"
                            }
                            summary = repo.loadState()
                            guard = repo.loadGuard()
                            busy = false
                        }
                    }
                }, Modifier.weight(1f), ActionTone.PRIMARY, enabled = !busy)
                ManagerActionButton("刷新统计", {
                    if (!busy) {
                        scope.launch {
                            busy = true
                            refreshFromRepo()
                            busy = false
                        }
                    }
                }, Modifier.weight(1f), ActionTone.NEUTRAL, enabled = !busy)
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
        }

        if (mode == AccountProtectionMode.CUSTOM) {
            ManagerSection("自定义限额") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IntField("延迟最小(秒)", limits.sendDelayMinSeconds, Modifier.weight(1f)) {
                        limits = limits.copy(sendDelayMinSeconds = it)
                    }
                    IntField("延迟最大(秒)", limits.sendDelayMaxSeconds, Modifier.weight(1f)) {
                        limits = limits.copy(sendDelayMaxSeconds = it)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IntField("同会话间隔(秒)", limits.sessionMinIntervalSeconds, Modifier.weight(1f)) {
                        limits = limits.copy(sessionMinIntervalSeconds = it)
                    }
                    IntField("每分钟上限", limits.minuteLimit, Modifier.weight(1f)) {
                        limits = limits.copy(minuteLimit = it)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IntField("每小时上限", limits.hourLimit, Modifier.weight(1f)) {
                        limits = limits.copy(hourLimit = it)
                    }
                    IntField("每天上限", limits.dayLimit, Modifier.weight(1f)) {
                        limits = limits.copy(dayLimit = it)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IntField("群每小时上限", limits.groupHourLimit, Modifier.weight(1f)) {
                        limits = limits.copy(groupHourLimit = it)
                    }
                    IntField("群每天上限", limits.groupDayLimit, Modifier.weight(1f)) {
                        limits = limits.copy(groupDayLimit = it)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IntField("近期好友天数", limits.privateRecentDays, Modifier.weight(1f)) {
                        limits = limits.copy(privateRecentDays = it)
                    }
                    IntField("陌生人冷却(秒)", limits.strangerCooldownSeconds, Modifier.weight(1f)) {
                        limits = limits.copy(strangerCooldownSeconds = it)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IntField("单条长度上限", limits.maxReplyChars, Modifier.weight(1f)) {
                        limits = limits.copy(maxReplyChars = it)
                    }
                    IntField("连续冷场次数", limits.proactiveStopAfter, Modifier.weight(1f)) {
                        limits = limits.copy(proactiveStopAfter = it)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IntField("夜间开始(时)", limits.quietStartHour, Modifier.weight(1f)) {
                        limits = limits.copy(quietStartHour = it)
                    }
                    IntField("夜间结束(时)", limits.quietEndHour, Modifier.weight(1f)) {
                        limits = limits.copy(quietEndHour = it)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IntField("冷场暂停(秒)", limits.proactivePauseSeconds, Modifier.weight(1f)) {
                        limits = limits.copy(proactivePauseSeconds = it)
                    }
                    IntField("异常冷却(秒)", limits.abnormalCooldownSeconds, Modifier.weight(1f)) {
                        limits = limits.copy(abnormalCooldownSeconds = it)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IntField("冷场判定窗口(秒)", limits.noReplyWindowSeconds, Modifier.weight(1f)) {
                        limits = limits.copy(noReplyWindowSeconds = it)
                    }
                }
                SwitchRow("新号模式（前三天限额减半，4-7 天 75%）", limits.newAccountMode) {
                    limits = limits.copy(newAccountMode = it)
                }
                SwitchRow("过滤链接", limits.blockLinks) { limits = limits.copy(blockLinks = it) }
                SwitchRow("过滤二维码", limits.blockQr) { limits = limits.copy(blockQr = it) }
                SwitchRow("过滤手机号", limits.blockPhone) { limits = limits.copy(blockPhone = it) }
                SwitchRow("不重复同一句", limits.blockDuplicate) { limits = limits.copy(blockDuplicate = it) }
                SwitchRow("不主动发图/视频", limits.blockMedia) { limits = limits.copy(blockMedia = it) }
            }
        }

        ManagerSection("当前生效限额") {
            StatusLine("随机延迟", "${limits.sendDelayMinSeconds}–${limits.sendDelayMaxSeconds} 秒", null)
            StatusLine("同会话最小间隔", "${limits.sessionMinIntervalSeconds} 秒", null)
            StatusLine("全局上限", "分钟 ${limits.minuteLimit} / 小时 ${limits.hourLimit} / 天 ${limits.dayLimit}", null)
            StatusLine("群聊主动上限", "每群每小时 ${limits.groupHourLimit} / 每天 ${limits.groupDayLimit}", null)
            StatusLine("私聊策略", "近期 ${limits.privateRecentDays} 天；陌生人首条冷却 ${limits.strangerCooldownSeconds} 秒", null)
            StatusLine("内容过滤", buildString {
                val enabled = buildList {
                    if (limits.blockLinks) add("链接")
                    if (limits.blockQr) add("二维码")
                    if (limits.blockPhone) add("手机号")
                    if (limits.blockDuplicate) add("重复")
                    if (limits.blockMedia) add("图/视频")
                }
                append(enabled.ifEmpty { listOf("关闭") }.joinToString("、"))
                append("；单条 ≤ ${limits.maxReplyChars} 字")
            }, null)
            StatusLine("夜间静默", "${limits.quietStartHour}:00–${limits.quietEndHour}:00 仅回 @ 和私聊，不主动群聊", null)
            StatusLine("群聊冷场", "连续 ${limits.proactiveStopAfter} 次没人接话暂停 ${limits.proactivePauseSeconds / 60} 分钟", null)
            StatusLine("异常保护", "LOGGED_OUT/登录失败/异常退出即停发与自动重连，冷却 ${limits.abnormalCooldownSeconds / 60} 分钟", null)
            Text("新号模式按首次使用时间计算：前 3 天限额 50%，第 4–7 天 75%，之后 100%；0 表示该上限不限制（默认档均为正数）。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("提示：账号异常时设置页会显示冷却状态；可在 NapCat/QQ 页重新扫码登录后自动恢复，或等待冷却结束。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun IntField(label: String, value: Int, modifier: Modifier = Modifier, onChange: (Int) -> Unit) {
    OutlinedTextField(
        value = value.toString(),
        onValueChange = { raw ->
            raw.filter { it.isDigit() }.take(8).toIntOrNull()?.let(onChange)
        },
        label = { Text(label, style = MaterialTheme.typography.bodySmall) },
        singleLine = true,
        modifier = modifier,
    )
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
