package io.astrbot.android

import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.astrbot.android.core.ProcessState
import io.astrbot.android.core.ServiceId
import io.astrbot.android.runtime.ManagerState
import io.astrbot.android.runtime.NetworkSnapshot
import io.astrbot.android.runtime.InternetState
import io.astrbot.android.runtime.ResourceSnapshot
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import android.text.format.Formatter
import java.text.DateFormat
import java.util.Date

internal enum class ManagerPage(private val labelResource: Int, val icon: Int) {
    HOME(R.string.ui_home, R.drawable.ic_home),
    TERMINAL(R.string.terminal_name, R.drawable.ic_terminal),
    TASKS(R.string.tasks_title, R.drawable.ic_tasks),
    WEBSITES(R.string.websites_title, R.drawable.ic_link),
    SETTINGS(R.string.ui_settings, R.drawable.ic_settings),
;
    val label: String get() = AppText.get(labelResource)
}

@Composable internal fun ManagerTheme(content: @Composable () -> Unit) {
    val colors = if (isSystemInDarkTheme()) darkColorScheme(
        primary = Color(0xFFB9C4FF), onPrimary = Color(0xFF14235B),
        primaryContainer = Color(0xFF293760), onPrimaryContainer = Color(0xFFDCE4FF),
        secondaryContainer = Color(0xFF2B385E), onSecondaryContainer = Color(0xFFDCE4FF),
        tertiary = Color(0xFF73DFBD), onBackground = Color(0xFFEEF1FF),
        background = Color(0xFF0E1321), surface = Color(0xFF141B2C),
        onSurface = Color(0xFFEEF1FF), onSurfaceVariant = Color(0xFFAFBAD2),
        surfaceContainer = Color(0xFF252F45), surfaceContainerLow = Color(0xFF182134),
        outlineVariant = Color(0xFF2A354C),
    ) else lightColorScheme(
        primary = Color(0xFF4055CA), onPrimary = Color.White,
        primaryContainer = Color(0xFFE9EDFF), onPrimaryContainer = Color(0xFF3046B3),
        secondaryContainer = Color(0xFFE9EDFF), onSecondaryContainer = Color(0xFF3046B3),
        tertiary = Color(0xFF08765E), onBackground = Color(0xFF172341),
        background = Color(0xFFF3F5FB), surface = Color.White,
        onSurface = Color(0xFF172341), onSurfaceVariant = Color(0xFF556382),
        surfaceContainer = Color(0xFFEFF2FA), surfaceContainerLow = Color.White,
        outlineVariant = Color(0xFFE2E7F2),
    )
    val typography = Typography(
        headlineSmall = TextStyle(fontSize = 23.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold),
        titleLarge = TextStyle(fontSize = 19.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold),
        titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold),
        titleSmall = TextStyle(fontSize = 14.sp, lineHeight = 21.sp, fontWeight = FontWeight.Medium),
        bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 23.sp),
        bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 21.sp),
        bodySmall = TextStyle(fontSize = 13.sp, lineHeight = 20.sp),
        labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
        labelMedium = TextStyle(fontSize = 13.sp, lineHeight = 19.sp, fontWeight = FontWeight.Medium),
        labelSmall = TextStyle(fontSize = 12.sp, lineHeight = 17.sp),
    )
    MaterialTheme(colorScheme = colors, typography = typography,
        shapes = Shapes(small = RoundedCornerShape(8.dp), medium = RoundedCornerShape(12.dp), large = RoundedCornerShape(16.dp)),
        content = content)
}

@Composable internal fun ManagerHeader(page: ManagerPage, state: ManagerState, title: String? = null, onBack: (() -> Unit)? = null) {
    Column(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = if (onBack == null) 20.dp else 8.dp, vertical = if (onBack == null) 12.dp else 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (onBack != null) IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_back), AppText.get(R.string.ui_go_back), Modifier.size(20.dp)) }
            if (page == ManagerPage.HOME && title == null) ManagerAppLogo(Modifier.size(30.dp))
            Text(title ?: if (page == ManagerPage.HOME) "AstrBot" else page.label, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = if (title == null) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleLarge)
            if (page == ManagerPage.HOME && title == null) Text(AppText.get(R.string.ui_manager), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (page == ManagerPage.HOME && title == null) {
                Spacer(Modifier.weight(1f))
                Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.primaryContainer) {
                    Text("v${BuildConfig.VERSION_NAME}", Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
                }
            }
        }
        if (state.busy) {
            Text(if (state.executing) state.phase else AppText.get(R.string.ui_preparing_runtime_tasks), Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp))
        }
    }
}

@Composable internal fun ManagerBottomBar(page: ManagerPage, onSelect: (ManagerPage) -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(Modifier.fillMaxWidth().navigationBarsPadding().selectableGroup()) {
                ManagerPage.entries.forEach { destination ->
                    val active = page == destination
                    Column(Modifier.weight(1f).selectable(active, role = Role.Tab, onClick = { onSelect(destination) })
                        .padding(vertical = 9.dp), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Icon(painterResource(destination.icon), null, Modifier.size(22.dp),
                            tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(destination.label, Modifier.clearAndSetSemantics { contentDescription = AppText.get(R.string.ui_page, destination.label) },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable internal fun ManagerGlyph(icon: Int, color: Color = MaterialTheme.colorScheme.primary) {
    Box(Modifier.size(34.dp).background(color.copy(alpha = 0.09f), RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
        Icon(painterResource(icon), null, Modifier.size(19.dp), tint = color)
    }
}

@Composable internal fun ManagerAppLogo(modifier: Modifier = Modifier.size(32.dp)) {
    Image(painterResource(R.drawable.app_logo), AppText.get(R.string.ui_app_icon), modifier.clip(MaterialTheme.shapes.small), contentScale = ContentScale.Crop)
}

@Composable internal fun ManagerServiceLogo(id: ServiceId) {
    val color = if (id == ServiceId.ASTRBOT) Color(0xFF2F86BD) else Color(0xFF9270D7)
    Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(color.copy(alpha = 0.08f)),
        contentAlignment = Alignment.Center) {
        Image(painterResource(R.drawable.logo_astrbot),
            contentDescription = AppText.get(R.string.ui_logo, id.label), contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize().padding(if (id == ServiceId.ASTRBOT) 2.dp else 1.dp))
    }
}

@Composable internal fun ManagerNotice(title: String, text: String, error: Boolean = false, onClick: (() -> Unit)? = null) {
    val color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    Surface(Modifier.fillMaxWidth().then(if (onClick == null) Modifier else Modifier.clickable(onClick = onClick)), shape = MaterialTheme.shapes.medium, color = color.copy(alpha = 0.07f)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(painterResource(R.drawable.ic_info), null, Modifier.size(17.dp), tint = color)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.labelMedium, color = color)
                Text(text, style = MaterialTheme.typography.bodySmall, color = color)
            }
            if (onClick != null) Icon(painterResource(R.drawable.ic_chevron), null, Modifier.size(14.dp), tint = color)
        }
    }
}

@Composable internal fun ManagerSection(title: String, padded: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column {
            Text(title, Modifier.padding(start = 16.dp, end = 16.dp, top = 15.dp, bottom = 5.dp)
                .semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            Column(if (padded) Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 16.dp) else Modifier,
                verticalArrangement = Arrangement.spacedBy(if (padded) 10.dp else 0.dp), content = content)
        }
    }
}

@Composable internal fun ManagerSettingsRow(title: String, icon: Int, subtitle: String? = null, value: String? = null,
    enabled: Boolean = true, divider: Boolean = true, onClick: () -> Unit) {
    Column {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = enabled, onClick = onClick).padding(horizontal = 14.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ManagerGlyph(icon, if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, style = MaterialTheme.typography.bodyMedium,
                    color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            value?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Icon(painterResource(R.drawable.ic_chevron), null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (divider) HorizontalDivider(Modifier.padding(start = 60.dp), color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable internal fun ManagerProcessBadge(process: ProcessState) {
    val color = when (process) {
        ProcessState.RUNNING -> if (isSystemInDarkTheme()) Color(0xFF73D6AE) else Color(0xFF159B71)
        ProcessState.CRASHED -> MaterialTheme.colorScheme.error
        ProcessState.STARTING, ProcessState.STOPPING -> Color(0xFFC68B27)
        ProcessState.STOPPED -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(shape = RoundedCornerShape(6.dp), color = color.copy(alpha = 0.09f)) {
        Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Box(Modifier.size(5.dp).background(color, RoundedCornerShape(5.dp)))
            Text(when (process) {
                ProcessState.STOPPED -> AppText.get(R.string.ui_stopped); ProcessState.STARTING -> AppText.get(R.string.ui_starting); ProcessState.RUNNING -> AppText.get(R.string.ui_running)
                ProcessState.STOPPING -> AppText.get(R.string.ui_stopping); ProcessState.CRASHED -> AppText.get(R.string.ui_crashed)
            }, style = MaterialTheme.typography.labelSmall, color = color)
        }
    }
}

@Composable internal fun ManagerResources(snapshot: ResourceSnapshot, compact: Boolean = false) {
    val context = LocalContext.current
    var details by remember { mutableStateOf(false) }
    fun size(bytes: Long?) = bytes?.let { Formatter.formatShortFileSize(context, it) } ?: "—"
    val memory = snapshot.memory
    val amount = memory.totalKiB ?: memory.partialKiB
    Surface(Modifier.fillMaxWidth().clickable { details = true }, shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(if (compact) 12.dp else 16.dp), verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(AppText.get(R.string.ui_app_memory), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(size(amount?.let { it * 1024 }), style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(AppText.get(R.string.ui_device_ram), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(size(snapshot.physicalMemoryBytes), style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(AppText.get(R.string.ui_app_share), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(snapshot.memoryPercent?.let { String.format(AppText.locale, "%.1f%%", it) } ?: "—",
                        style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge)
                }
            }
            val status = when {
                snapshot.checkedAtMillis == null -> AppText.get(R.string.ui_reading_resource_usage)
                memory.complete -> AppText.get(R.string.ui_measured_processes, memory.measured)
                memory.partialKiB != null -> AppText.get(R.string.ui_partial_processes, memory.measured, memory.observed)
                else -> AppText.get(R.string.ui_memory_usage_unavailable)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(status, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                snapshot.checkedAtMillis?.takeIf { !compact }?.let {
                    Text(DateFormat.getTimeInstance(DateFormat.SHORT, AppText.locale).format(Date(it)), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(painterResource(R.drawable.ic_info), AppText.get(R.string.ui_about_resource_usage), Modifier.size(15.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if (details) AlertDialog(onDismissRequest = { details = false }, title = { Text(AppText.get(R.string.ui_about_resource_usage)) }, text = {
        Text(AppText.get(R.string.ui_app_memory_is_the_total_pss_of_the_manager))
    }, confirmButton = { TextButton(onClick = { details = false }) { Text(AppText.get(R.string.ui_ok)) } })
}
