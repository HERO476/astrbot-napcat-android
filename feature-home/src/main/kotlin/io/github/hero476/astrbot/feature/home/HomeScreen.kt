package io.github.hero476.astrbot.feature.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hero476.astrbot.core.design.ActionButton
import io.github.hero476.astrbot.core.design.ActionTone
import io.github.hero476.astrbot.core.design.InfoRow
import io.github.hero476.astrbot.core.design.LogPanel
import io.github.hero476.astrbot.core.design.SectionCard
import io.github.hero476.astrbot.core.design.StatusPill
import io.github.hero476.astrbot.core.design.StatusTone
import io.github.hero476.astrbot.core.logging.LogLine
import io.github.hero476.astrbot.core.model.DeviceInfo
import io.github.hero476.astrbot.core.model.RuntimeCommand
import io.github.hero476.astrbot.core.model.RuntimeSnapshot
import io.github.hero476.astrbot.core.model.RuntimeState
import io.github.hero476.astrbot.core.runtime.RuntimeFacade
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
fun HomeRoute(runtime: RuntimeFacade) {
    val scope: CoroutineScope = androidx.compose.runtime.rememberCoroutineScope()
    val snapshot by runtime.snapshot.collectAsStateWithLifecycle()
    val logs by runtime.logs.collectAsStateWithLifecycle()
    HomeScreen(
        snapshot = snapshot,
        deviceInfo = runtime.deviceInfo,
        logs = logs,
        onStart = { scope.launch { runtime.execute(RuntimeCommand.StartTest) } },
        onStop = { scope.launch { runtime.execute(RuntimeCommand.Stop) } },
        onReset = { scope.launch { runtime.execute(RuntimeCommand.Reset) } },
    )
}

@Composable
fun HomeScreen(
    snapshot: RuntimeSnapshot,
    deviceInfo: DeviceInfo,
    logs: List<LogLine>,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onReset: () -> Unit,
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Column {
                Text(text = "AstrBot 随身版", style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "Phase 0 · PRoot 最小运行时验证",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                )
            }
        }

        item {
            SectionCard(
                title = "运行时状态",
                subtitle = "包名 io.github.hero476.astrbot · 与旧版 10068 并存",
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusPill(
                        text = stateLabel(snapshot.state),
                        tone = stateTone(snapshot.state),
                    )
                    Text(
                        text = snapshot.state.name,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    )
                }
                snapshot.failure?.let { failure ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = failure,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (snapshot.exitCode != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "最近退出码: ${snapshot.exitCode}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                    )
                }
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ActionButton(
                        text = if (snapshot.state == RuntimeState.STARTING) "启动中…" else "启动测试运行时",
                        tone = ActionTone.PRIMARY,
                        onClick = onStart,
                        enabled = snapshot.canStart,
                        modifier = Modifier.weight(1f),
                    )
                    ActionButton(
                        text = if (snapshot.state == RuntimeState.STARTING) "取消启动" else "停止",
                        tone = ActionTone.DANGER,
                        onClick = onStop,
                        enabled = snapshot.canStop,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (snapshot.canReset) {
                    Spacer(Modifier.height(8.dp))
                    ActionButton(
                        text = "重置状态",
                        tone = ActionTone.NEUTRAL,
                        onClick = onReset,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        item {
            SectionCard(
                title = "设备信息",
                subtitle = "ABI / Android 版本 / 内存页大小",
            ) {
                InfoRow(label = "ABI", value = deviceInfo.abiSummary)
                InfoRow(label = "Android 版本", value = "${deviceInfo.androidRelease} (API ${deviceInfo.sdkInt})")
                InfoRow(
                    label = "内存页大小",
                    value = deviceInfo.pageSizeLabel + if (deviceInfo.is16KbPage) " · 16KB 页设备" else "",
                )
                InfoRow(label = "设备型号", value = deviceInfo.deviceModel)
            }
        }

        item {
            val visibleLogs = logs.takeLast(200).map { line -> "[${line.source}] ${line.text}" }
            SectionCard(
                title = "PRoot 输出",
                subtitle = "最近 ${visibleLogs.size} 条 / 共 ${logs.size} 条",
            ) {
                LogPanel(
                    lines = visibleLogs,
                    emptyHint = "尚未启动。点击「启动测试运行时」后在 PRoot guest 内执行测试命令并回显输出。",
                )
            }
        }
    }
}

private fun stateLabel(state: RuntimeState): String = when (state) {
    RuntimeState.STOPPED -> "已停止 · Stopped"
    RuntimeState.STARTING -> "启动中 · Starting"
    RuntimeState.RUNNING -> "运行中 · Running"
    RuntimeState.FAILED -> "失败 · Failed"
    RuntimeState.STOPPING -> "停止中 · Stopping"
}

private fun stateTone(state: RuntimeState): StatusTone = when (state) {
    RuntimeState.STOPPED -> StatusTone.NEUTRAL
    RuntimeState.STARTING, RuntimeState.STOPPING -> StatusTone.ACTIVE
    RuntimeState.RUNNING -> StatusTone.SUCCESS
    RuntimeState.FAILED -> StatusTone.ERROR
}
