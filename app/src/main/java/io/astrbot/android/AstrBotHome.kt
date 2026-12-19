package io.astrbot.android

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.astrbot.android.core.*
import io.astrbot.android.runtime.*

@Composable internal fun AstrBotHome(state: ManagerState, network: NetworkSnapshot, resources: ResourceSnapshot,
    platforms: List<MessagePlatformStatus>, onCommand: (String) -> Unit, onOpen: (String) -> Unit,
    onDetails: () -> Unit, onLogs: () -> Unit, onPlatforms: (MessagePlatform) -> Unit, onNotice: (String, String) -> Unit,
    onNapCatCommand: (String) -> Unit, onNapCat: () -> Unit, onDesktop: () -> Unit) {
    val status = state.services.getValue(ServiceId.ASTRBOT)
    val stop = status.desiredRunning || status.process != ProcessState.STOPPED
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        ManagerStatusStrip(state, onNotice)
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ManagerServiceLogo(ServiceId.ASTRBOT)
                    Column(Modifier.weight(1f)) {
                        Text("AstrBot", style = MaterialTheme.typography.titleMedium)
                        Text(state.versions["AstrBot"] ?: AppText.get(R.string.home_core_version_pending),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    ManagerProcessBadge(status.displayedProcess)
                }
                Text(if (!state.componentsReady) AppText.get(R.string.home_initialize_hint) else status.localizedSummary(),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (!state.componentsReady) {
                    ManagerActionButton(AppText.get(R.string.ui_initialize_runtime), { onCommand("initialize") },
                        Modifier.fillMaxWidth(), enabled = !state.busy)
                } else {
                    ManagerActionButton(AppText.get(R.string.home_dashboard), { onOpen("") },
                        Modifier.fillMaxWidth(), enabled = status.canOpenWebUi)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ManagerActionButton(AppText.get(if (stop) R.string.ui_stop else R.string.ui_start),
                            { onCommand(if (stop) "stop" else "start") }, Modifier.weight(1f),
                            if (stop) ActionTone.STOP else ActionTone.START, enabled = if (stop) state.canStop(ServiceId.ASTRBOT) else !state.busy)
                        ManagerActionButton(AppText.get(R.string.ui_restart), { onCommand("restart") }, Modifier.weight(1f),
                            ActionTone.RESTART, enabled = !state.busy && stop)
                        ManagerActionButton(AppText.get(R.string.ui_details), onDetails, Modifier.weight(1f), ActionTone.NEUTRAL)
                    }
                }
            }
        }
        QqTakeoverCard(state, onNapCatCommand, onNapCat, onDesktop)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            listOf(Triple(R.string.home_models, R.drawable.ic_ai) { onOpen("providers") },
                Triple(R.string.home_plugins, R.drawable.ic_bot) { onOpen("extension") },
                Triple(R.string.home_personas, R.drawable.ic_persona) { onOpen("persona") },
                Triple(R.string.home_logs, R.drawable.ic_logs, onLogs)).forEach { (label, icon, action) ->
                Surface(Modifier.weight(1f), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(Modifier.clickable(enabled = label == R.string.home_logs || status.canOpenWebUi, onClick = action)
                        .padding(vertical = 14.dp), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val enabled = label == R.string.home_logs || status.canOpenWebUi
                        Icon(painterResource(icon), null, Modifier.size(22.dp), tint = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f))
                        Text(AppText.get(label), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f))
                    }
                }
            }
        }
        ManagerResources(resources, compact = true)
        PlatformSummaryCards(platforms, onPlatforms)
        if (network.state != InternetState.VALIDATED) Text(network.title + " · " + network.detail,
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private enum class TakeoverStage { INIT, QQ, CONFIGURE, START, RUNNING }

/** One home entry for Linux QQ: each stage exposes exactly one primary action. */
@Composable private fun QqTakeoverCard(state: ManagerState, onCommand: (String) -> Unit, onNapCat: () -> Unit, onDesktop: () -> Unit) {
    val napcat by NapCatStore.state.collectAsStateWithLifecycle()
    val configuration = napcat.configuration
    val stage = when {
        !state.componentsReady -> TakeoverStage.INIT
        !configuration.qqInstalled -> TakeoverStage.QQ
        !configuration.programInstalled || !configuration.injected -> TakeoverStage.CONFIGURE
        !napcat.running -> TakeoverStage.START
        else -> TakeoverStage.RUNNING
    }
    val busy = state.busy || napcat.busy
    var lastAction by remember { mutableStateOf<String?>(null) }
    fun run(action: String) { lastAction = action; onCommand(action) }
    fun takeOver() {
        val decision = decideTakeover(
            environmentInstalled = state.environmentInstalled,
            componentsReady = state.componentsReady,
            running = napcat.running,
            starting = napcat.starting || napcat.busy,
            busy = state.busy,
            pendingRequest = false,
            lastOperationFailed = !napcat.running && !busy &&
                isNapCatRelatedFailure(napcat.error, state.error, state.problem?.operation),
        )
        if (decision.openQrPage) onDesktop()
        decision.startupAction?.let { run(it) }
    }
    val account = napcat.onlineUin ?: configuration.uin
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(painterResource(R.drawable.platform_qq), null, Modifier.size(28.dp), tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f)) {
                    Text(AppText.get(R.string.home_qq_takeover), style = MaterialTheme.typography.titleMedium)
                    Text(AppText.get(R.string.home_qq_subtitle), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(AppText.get(if (napcat.running) R.string.home_qq_running else R.string.home_qq_idle),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (napcat.running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(when (stage) {
                TakeoverStage.INIT -> AppText.get(R.string.home_qq_stage_init)
                TakeoverStage.QQ -> AppText.get(R.string.home_qq_stage_install)
                TakeoverStage.CONFIGURE -> AppText.get(R.string.home_qq_stage_configure)
                TakeoverStage.START -> AppText.get(R.string.home_qq_stage_ready)
                TakeoverStage.RUNNING -> AppText.get(R.string.home_qq_stage_running,
                    account ?: AppText.get(R.string.home_qq_no_login))
            }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (napcat.running) Text(AppText.get(R.string.home_qq_ports,
                AppText.get(if (napcat.oneBotListening) R.string.napcat_port_listening else R.string.napcat_port_closed),
                AppText.get(if (napcat.astrBotListening) R.string.napcat_port_listening else R.string.napcat_port_closed)),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(state.phase, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            } else if (lastAction != null) (napcat.error ?: state.error)?.let { message ->
                Text(message.take(200), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            ManagerActionButton(AppText.get(when (stage) {
                TakeoverStage.INIT -> R.string.home_qq_action_init
                TakeoverStage.RUNNING -> R.string.home_qq_action_open
                else -> R.string.home_qq_action_scan
            }), {
                when (stage) {
                    TakeoverStage.INIT -> { onDesktop(); if (!busy) run("initialize") }
                    // One tap: open the QR page immediately; idle startup runs in background.
                    else -> takeOver()
                }
            }, Modifier.fillMaxWidth(), if (stage == TakeoverStage.RUNNING) ActionTone.NEUTRAL else ActionTone.START, enabled = true)
            Text(AppText.get(R.string.home_qq_scan_hint), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (napcat.running) ManagerActionButton(AppText.get(R.string.home_qq_stop), { run("napcat-stop") },
                    Modifier.weight(1f), ActionTone.STOP, enabled = !busy)
                if (lastAction != null && !busy) ManagerActionButton(AppText.get(R.string.home_qq_retry),
                    { lastAction?.let { run(it) } }, Modifier.weight(1f), ActionTone.RESTART, enabled = !busy)
                TextButton(onClick = onNapCat, enabled = true, modifier = Modifier.weight(1f)) {
                    Text(AppText.get(R.string.home_qq_manual))
                }
            }
        }
    }
}
