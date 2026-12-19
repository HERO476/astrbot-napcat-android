package io.astrbot.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.astrbot.android.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock

private enum class NapCatPage(val title: Int) { HOME(R.string.napcat_name), LOGS(R.string.napcat_logs) }

/** NapCat (OneBot v11) status and control; the process itself is owned by RuntimeService. */
class NapCatActivity : LocalizedActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { ManagerTheme { NapCatScreen() } }
    }

    override fun onStart() {
        super.onStart()
        lifecycleScope.launch {
            refreshInstallationSafely(this@NapCatActivity, "NapCatActivity.onStart")
            runCatching { RuntimeService.command(this@NapCatActivity, "napcat-bootstrap") }
        }
    }

    @Composable private fun NapCatScreen() {
        val state by NapCatStore.state.collectAsStateWithLifecycle()
        val manager by RuntimeStore.state.collectAsStateWithLifecycle()
        val repository = remember { NapCatRepository(this) }
        val owner = LocalLifecycleOwner.current
        val scope = rememberCoroutineScope()
        var page by rememberSaveable { mutableStateOf(NapCatPage.HOME) }
        var configuration by remember { mutableStateOf(repository.configuration()) }
        var probe by remember { mutableStateOf(NapCatProbe()) }
        var logs by remember { mutableStateOf("") }
        var paused by rememberSaveable { mutableStateOf(false) }
        var confirmation by rememberSaveable { mutableStateOf<String?>(null) }
        var errorDetail by remember { mutableStateOf<String?>(null) }
        var importing by remember { mutableStateOf(false) }
        var installingDeb by remember { mutableStateOf(false) }
        var debRequest by rememberSaveable { mutableStateOf<String?>(null) }
        val presets = remember { PresetRepository(this) }
        var autoApprove by remember { mutableStateOf(presets.autoApproveFriend()) }
        var autoApproveBusy by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { autoApprove = presets.autoApproveFriend() }
        var failure by remember { mutableStateOf<String?>(null) }
        var pending by rememberSaveable { mutableStateOf<String?>(null) }
        val enabled = !manager.busy && !state.busy && !importing
        fun command(action: String) = RuntimeService.command(this, action)
        fun copy(label: String, value: String, sensitive: Boolean = false) {
            val clip = ClipData.newPlainText(label, value)
            if (sensitive && android.os.Build.VERSION.SDK_INT >= 33) clip.description.extras = android.os.PersistableBundle().apply {
                putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
            getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
            Toast.makeText(this, AppText.get(R.string.ui_copied, label), Toast.LENGTH_SHORT).show()
        }
        val importPackage = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                importing = true; failure = null
                try {
                    withContext(Dispatchers.IO) { repository.stagePackage(uri) }
                    pending = command("napcat-import")
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { failure = error.message ?: AppText.get(R.string.napcat_operation_failed) }
                finally { importing = false }
            }
        }
        // Fallback when every official QQ host fails: install a deb the user downloaded elsewhere.
        val pickQqDeb = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                installingDeb = true; failure = null
                try {
                    runCatching {
                        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    debRequest = RuntimeService.command(this@NapCatActivity, "desktop-qq-install-deb", sourceUri = uri.toString())
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { failure = error.message ?: AppText.get(R.string.napcat_operation_failed) }
                finally { installingDeb = false }
            }
        }
        fun back() { if (page == NapCatPage.HOME) finish() else page = NapCatPage.HOME }
        BackHandler { back() }
        LaunchedEffect(manager.completedOperation, pending, state.error, manager.error) {
            if (pending != null && manager.completedOperation == pending) {
                pending = null
                if (state.error == null && manager.error == null) Toast.makeText(this@NapCatActivity,
                    AppText.get(R.string.napcat_package_installed), Toast.LENGTH_SHORT).show()
            }
        }
        LaunchedEffect(debRequest, state.error, manager.completedOperation) {
            if (debRequest != null && manager.completedOperation == debRequest) {
                debRequest = null
                if (state.error == null && manager.error == null) Toast.makeText(this@NapCatActivity,
                    AppText.get(R.string.napcat_qq_deb_installed), Toast.LENGTH_SHORT).show()
            }
        }
        LaunchedEffect(owner, page, paused, state.running, configuration.programInstalled) {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                var tick = 0
                while (isActive) {
                    val snapshot = withContext(Dispatchers.IO) { repository.configuration() }
                    configuration = snapshot
                    if (page == NapCatPage.LOGS && !paused) {
                        logs = withContext(Dispatchers.IO) { repository.diagnosticTail() }
                    }
                    if (page == NapCatPage.HOME && snapshot.programInstalled) {
                        val next = withContext(Dispatchers.IO) { runCatching { repository.probe(queryLogin = false) }.getOrNull() }
                        if (next != null) probe = next
                    }
                    tick++
                    delay(if (page == NapCatPage.LOGS) 1000 else 2000)
                }
            }
        }
        val installed = configuration.programInstalled
        val injected = configuration.injected
        val running = state.running
        val status = when {
            state.error != null && !running -> AppText.get(R.string.napcat_status_error)
            !installed -> AppText.get(R.string.napcat_status_uninstalled)
            !configuration.qqInstalled -> AppText.get(R.string.napcat_status_qq_missing)
            !injected -> AppText.get(R.string.napcat_status_inject_required)
            state.starting -> AppText.get(R.string.napcat_status_starting)
            running -> AppText.get(R.string.napcat_status_running)
            else -> AppText.get(R.string.napcat_status_stopped)
        }
        // Same authoritative online state source as the home page (NapCatEngine monitorLoop).
        val account = state.onlineUin
        Scaffold(topBar = {
            Row(Modifier.fillMaxWidth().statusBarsPadding().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { back() }) { Icon(painterResource(R.drawable.ic_back), AppText.get(R.string.ui_back), Modifier.size(22.dp)) }
                Text(AppText.get(page.title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                if (page == NapCatPage.HOME) IconButton(onClick = { command("napcat-refresh") }, enabled = !manager.busy) {
                    Icon(painterResource(R.drawable.ic_restart), AppText.get(R.string.ui_refresh), Modifier.size(22.dp))
                }
            }
        }) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).navigationBarsPadding()
                .padding(horizontal = 16.dp).padding(top = 8.dp, bottom = 12.dp)
                .then(if (page != NapCatPage.LOGS) Modifier.verticalScroll(rememberScrollState()) else Modifier),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (page) {
                    NapCatPage.HOME -> {
                        ManagerSection(AppText.get(R.string.napcat_status_detail)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                ManagerGlyph(R.drawable.platform_qq)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(AppText.get(R.string.napcat_name), style = MaterialTheme.typography.titleMedium)
                                    Text(status, style = MaterialTheme.typography.bodySmall,
                                        color = if (state.error != null && !running) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            Text(if (configuration.version != null) AppText.get(R.string.napcat_version, configuration.version, repository.qqVersion)
                                else AppText.get(R.string.napcat_version_unknown), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(AppText.get(if (account != null) R.string.napcat_qq_online else R.string.napcat_qq_offline,
                                account ?: ""), style = MaterialTheme.typography.bodySmall,
                                color = if (account != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                            PortRow(AppText.get(R.string.napcat_port_3001), probe.oneBotListening || state.oneBotListening)
                            PortRow(AppText.get(R.string.napcat_port_6199), probe.astrBotListening || state.astrBotListening)
                            PortRow(AppText.get(R.string.napcat_astrbot_platform), state.astrBotPlatform)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(AppText.get(R.string.napcat_token), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                TextButton(onClick = { copy(AppText.get(R.string.napcat_token), repository.token(), true) }) {
                                    Text(AppText.get(R.string.napcat_copy_token))
                                }
                            }
                            if (state.busy || pending != null) {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                                Text(manager.phase, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                            }
                            (failure ?: state.error ?: manager.error)?.let { message ->
                                ManagerNotice(AppText.get(R.string.napcat_operation_failed), message.take(160), true) { errorDetail = message }
                            }
                        }
                        ManagerSection(AppText.get(R.string.napcat_friend_section)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(AppText.get(R.string.napcat_friend_auto), style = MaterialTheme.typography.titleSmall)
                                    Text(AppText.get(R.string.napcat_friend_auto_summary), style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Switch(checked = autoApprove, enabled = !autoApproveBusy, onCheckedChange = { next ->
                                    scope.launch {
                                        autoApproveBusy = true
                                        val saved = runCatching { presets.setAutoApproveFriend(next) }.getOrDefault(false)
                                        autoApprove = presets.autoApproveFriend()
                                        autoApproveBusy = false
                                        Toast.makeText(this@NapCatActivity,
                                            AppText.get(if (saved) R.string.napcat_friend_auto_restart else R.string.napcat_friend_auto_failed),
                                            Toast.LENGTH_SHORT).show()
                                    }
                                })
                            }
                        }
                        ManagerSection(AppText.get(R.string.napcat_oneclick)) {
                            ManagerActionButton(AppText.get(R.string.napcat_oneclick),
                                { confirmation = "oneclick" }, Modifier.fillMaxWidth(),
                                ActionTone.START, enabled && manager.environmentInstalled)
                            Text(AppText.get(R.string.napcat_oneclick_hint), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (!configuration.qqInstalled) {
                                ManagerActionButton(AppText.get(if (installingDeb) R.string.napcat_qq_deb_staging
                                    else R.string.napcat_qq_deb_manual),
                                    { pickQqDeb.launch(arrayOf("application/vnd.debian.binary-package", "application/octet-stream", "*/*")) },
                                    Modifier.fillMaxWidth(), ActionTone.NEUTRAL, enabled && manager.environmentInstalled)
                                Text(AppText.get(R.string.napcat_qq_deb_hint), style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (!manager.environmentInstalled) Text(AppText.get(R.string.napcat_no_environment),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                        ManagerSection(AppText.get(R.string.napcat_package)) {
                            Text(AppText.get(R.string.napcat_bundled_hint), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(AppText.get(R.string.napcat_import_hint), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            ManagerActionButton(AppText.get(if (importing) R.string.napcat_importing else R.string.napcat_import),
                                { importPackage.launch(arrayOf("application/zip", "application/octet-stream")) },
                                Modifier.fillMaxWidth(), ActionTone.NEUTRAL, enabled && manager.environmentInstalled)
                            if (!manager.environmentInstalled) Text(AppText.get(R.string.napcat_no_environment),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                        ManagerSection(AppText.get(R.string.napcat_runtime)) {
                            ManagerActionButton(AppText.get(if (running) R.string.napcat_stop else R.string.napcat_start),
                                { command(if (running) "napcat-stop" else "napcat-start") }, Modifier.fillMaxWidth(),
                                if (running) ActionTone.STOP else ActionTone.START, enabled && installed && configuration.qqInstalled)
                            if (!running) Text(AppText.get(R.string.napcat_start_hint), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (running) {
                                ManagerActionButton(AppText.get(R.string.napcat_login_apply), { confirmation = "login" },
                                    Modifier.fillMaxWidth(), enabled = enabled)
                                Text(AppText.get(R.string.napcat_login_apply_hint), style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            ManagerActionButton(AppText.get(R.string.napcat_astrbot_apply), { confirmation = "astrbot" },
                                Modifier.fillMaxWidth(), ActionTone.NEUTRAL, enabled && installed)
                            Text(AppText.get(R.string.napcat_astrbot_apply_hint), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (installed && !injected) ManagerActionButton(AppText.get(R.string.napcat_inject), { command("napcat-inject") },
                                Modifier.fillMaxWidth(), ActionTone.RESTART, enabled && configuration.qqInstalled)
                        }
                        ManagerSection(AppText.get(R.string.napcat_settings), padded = false) {
                            ManagerSettingsRow(AppText.get(R.string.napcat_logs), R.drawable.ic_logs) { page = NapCatPage.LOGS }
                            ManagerSettingsRow(AppText.get(R.string.napcat_open_webui), R.drawable.ic_link,
                                AppText.get(R.string.napcat_webui)) { copy(AppText.get(R.string.napcat_webui), "http://127.0.0.1:${NapCatRepository.WEBUI_PORT}/webui/") }
                            ManagerSettingsRow(AppText.get(R.string.napcat_restart), R.drawable.ic_restart, enabled = enabled && running) { command("napcat-restart") }
                            ManagerSettingsRow(AppText.get(R.string.napcat_cleanup), R.drawable.ic_restart, AppText.get(R.string.napcat_cleanup_hint),
                                enabled = enabled) { confirmation = "cleanup" }
                            ManagerSettingsRow(AppText.get(R.string.napcat_uninstall), R.drawable.ic_settings, AppText.get(R.string.napcat_uninstall_hint),
                                enabled = enabled && installed, divider = false) { confirmation = "uninstall" }
                        }
                        Text(AppText.get(R.string.napcat_notice_legal), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(AppText.get(R.string.napcat_notice_version), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(AppText.get(R.string.napcat_license_notice), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    NapCatPage.LOGS -> ManagerLogViewer(logs, paused, { paused = !paused },
                        { copy(AppText.get(R.string.napcat_logs), logs) }, { copy(AppText.get(R.string.napcat_logs), logs) },
                        Modifier.weight(1f), onClear = {
                            RuntimeService.command(this@NapCatActivity, "clear-logs", logCategory = LogCategory.NAPCAT.name)
                            logs = ""
                        }, shareCategory = LogCategory.NAPCAT)
                }
            }
        }
        confirmation?.let { action -> AlertDialog(onDismissRequest = { confirmation = null },
            title = { Text(AppText.get(R.string.napcat_name)) }, text = { Text(AppText.get(when (action) {
                "login" -> R.string.napcat_login_apply_hint
                "astrbot" -> R.string.napcat_astrbot_apply_hint
                "oneclick" -> R.string.napcat_oneclick_confirm
                "cleanup" -> R.string.napcat_cleanup_confirm
                else -> R.string.napcat_uninstall_confirm
            })) }, confirmButton = { TextButton(onClick = {
                confirmation = null
                when (action) {
                    "login" -> command("napcat-after-login")
                    "astrbot" -> command("napcat-astrbot-apply")
                    "oneclick" -> command("napcat-oneclick")
                    "cleanup" -> command("napcat-cleanup")
                    else -> command("napcat-uninstall")
                }
            }) { Text(AppText.get(R.string.ui_ok)) } },
            dismissButton = { TextButton(onClick = { confirmation = null }) { Text(AppText.get(R.string.ui_cancel)) } }) }
        errorDetail?.let { message -> AlertDialog(onDismissRequest = { errorDetail = null },
            title = { Text(AppText.get(R.string.napcat_operation_failed)) },
            text = { Text(message, Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { errorDetail = null }) { Text(AppText.get(R.string.ui_ok)) } }) }
    }
}

@Composable private fun PortRow(label: String, ready: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        Text(AppText.get(if (ready) R.string.napcat_port_listening else R.string.napcat_port_closed),
            style = MaterialTheme.typography.labelMedium,
            color = if (ready) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
