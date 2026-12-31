package io.astrbot.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal enum class StarNavigationMode(val width: Dp) {
    BOTTOM(0.dp), RAIL(80.dp), SIDEBAR(196.dp)
}

internal data class StarWindow(
    val navigation: StarNavigationMode,
    val contentWidth: Dp,
    val layout: CompanionWidthClass,
    val splitSettings: Boolean,
) {
    val tablet get() = navigation != StarNavigationMode.BOTTOM
    val twoPanes get() = layout == CompanionWidthClass.EXPANDED
}

// The width here already excludes system bars and cutouts. Reserve navigation
// before testing whether editors and the list can actually fit next to each other.
internal fun starWindow(width: Dp, fontScale: Float): StarWindow {
    val extra = (fontScale - 1f).coerceAtLeast(0f)
    val paneMinimum = 752.dp + 400.dp * extra
    val navigation = when {
        width < CompanionCompactBreakpoint -> StarNavigationMode.BOTTOM
        width >= 1100.dp && width - StarNavigationMode.SIDEBAR.width >= paneMinimum && fontScale <= 1.5f -> StarNavigationMode.SIDEBAR
        else -> StarNavigationMode.RAIL
    }
    val usable = minOf(CompanionMaxContentWidth, width - navigation.width)
    val layout = when {
        navigation == StarNavigationMode.BOTTOM -> CompanionWidthClass.COMPACT
        usable >= paneMinimum && fontScale <= 1.65f -> CompanionWidthClass.EXPANDED
        else -> CompanionWidthClass.MEDIUM
    }
    return StarWindow(navigation, usable, layout, usable >= 672.dp + 380.dp * extra && fontScale <= 1.65f)
}

internal val LocalStarWindow = staticCompositionLocalOf { starWindow(390.dp, 1f) }

private val CompanionScreen.tabletLabel: String
    get() = when {
        isChat -> "会话设置"
        this == CompanionScreen.HOME -> "运行概览"
        this == CompanionScreen.PERSONA -> "人格管理"
        this == CompanionScreen.PERMISSIONS -> "后台权限"
        else -> title
    }

@Composable
private fun SideDestination(
    screen: CompanionScreen, tab: CompanionScreen, full: Boolean, onSelect: (CompanionScreen) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val selected = screen == tab || (screen.isChat && tab.isChat)
    val tint = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant
    val shape = MaterialTheme.shapes.medium
    val click = Modifier.fillMaxWidth().heightIn(min = if (full) 50.dp else 62.dp)
        .clip(shape).then(if (selected) Modifier.background(colors.primaryContainer) else Modifier)
        .testTag("nav-${tab.name}")
        .selectable(selected, role = Role.Tab) {
            if (!selected || tab == CompanionScreen.SETTINGS) onSelect(tab)
        }
    val icon: @Composable () -> Unit = {
        Icon(painterResource(tab.icon), null, Modifier.size(22.dp), tint = tint)
    }
    if (full) {
        Row(click.padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            icon()
            Text(tab.tabletLabel, style = MaterialTheme.typography.bodyLarge, color = tint,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium)
        }
    } else {
        Column(click.padding(vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            icon()
            Text(if (tab.isChat) "会话" else tab.navLabel, style = MaterialTheme.typography.labelSmall,
                color = tint, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium)
        }
    }
}

@Composable
private fun TabletNavigation(
    mode: StarNavigationMode, screen: CompanionScreen, onSelect: (CompanionScreen) -> Unit,
) {
    val full = mode == StarNavigationMode.SIDEBAR
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.width(mode.width).fillMaxHeight().testTag("tablet-navigation"),
        color = colors.surfaceContainerLow) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).selectableGroup()
                .padding(horizontal = if (full) 12.dp else 8.dp).padding(top = 14.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(if (full) 7.dp else 4.dp),
        ) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = if (full) 12.dp else 0.dp),
                horizontalArrangement = if (full) Arrangement.spacedBy(12.dp) else Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically) {
                ManagerAppLogo(Modifier.size(38.dp))
                if (full) Text("伴星", style = MaterialTheme.typography.headlineSmall)
            }
            Spacer(Modifier.height(if (full) 20.dp else 8.dp))
            CompanionScreen.phoneDestinations.forEach { tab -> SideDestination(screen, tab, full, onSelect) }
            HorizontalDivider(Modifier.padding(horizontal = 8.dp, vertical = 12.dp), color = colors.outlineVariant)
            SideDestination(screen, CompanionScreen.PERMISSIONS, full, onSelect)
            SideDestination(screen, CompanionScreen.SETTINGS, full, onSelect)
        }
    }
}

@Composable
private fun TabletTitle(
    window: StarWindow, screen: CompanionScreen, section: String?, hasUpdate: Boolean,
    onBack: () -> Unit, onSelect: (CompanionScreen) -> Unit,
) {
    val detail = section != null && !window.splitSettings
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min = 68.dp)
        .padding(start = if (detail || screen == CompanionScreen.UPDATE) 6.dp else 22.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (detail || screen == CompanionScreen.UPDATE) {
            IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_back), "返回", Modifier.size(22.dp)) }
        }
        Text(if (detail) section.orEmpty() else screen.tabletLabel,
            Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
        if (screen.isChat) {
            Box(Modifier.width(minOf(window.contentWidth * .54f, 344.dp))) { ChatSwitcher(screen, onSelect) }
        } else if (screen != CompanionScreen.UPDATE) {
            TextButton(onClick = { onSelect(CompanionScreen.UPDATE) }, modifier = Modifier.heightIn(min = 48.dp)) {
                if (hasUpdate) {
                    Box(Modifier.size(8.dp).background(colors.error, CircleShape))
                    Spacer(Modifier.width(8.dp))
                }
                Text(if (hasUpdate) "发现新版本" else "v${BuildConfig.VERSION_NAME}",
                    style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
                Spacer(Modifier.width(8.dp))
                Icon(painterResource(R.drawable.ic_update), "检查更新", Modifier.size(18.dp), tint = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun StarFrame(
    screen: CompanionScreen, section: String?, hasUpdate: Boolean,
    onBack: () -> Unit, onSelect: (CompanionScreen) -> Unit,
    progress: String? = null, message: String? = null, onDismiss: () -> Unit = {},
    systemInsets: WindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout),
    content: @Composable (CompanionWidthClass) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxSize().background(colors.background).windowInsetsPadding(systemInsets)) {
        val window = starWindow(maxWidth, LocalDensity.current.fontScale)
        val limit = when {
            screen == CompanionScreen.UPDATE || screen == CompanionScreen.PERMISSIONS -> 760.dp
            screen == CompanionScreen.SETTINGS && !window.splitSettings -> 720.dp
            !window.twoPanes && screen != CompanionScreen.HOME && screen != CompanionScreen.SETTINGS -> 760.dp
            else -> CompanionMaxContentWidth
        }
        CompositionLocalProvider(LocalStarWindow provides window, LocalContentColor provides colors.onBackground) {
            Row(Modifier.fillMaxSize()) {
                if (window.tablet) TabletNavigation(window.navigation, screen, onSelect)
                Column(Modifier.weight(1f).fillMaxHeight().imePadding(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Column(Modifier.widthIn(max = limit).fillMaxWidth().weight(1f).testTag("workspace")) {
                        if (window.tablet) TabletTitle(window, screen, section, hasUpdate, onBack, onSelect)
                        else StarHeader(screen, section, hasUpdate, onBack, onSelect)
                        if (progress != null) {
                            Text(progress, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall,
                                maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
                        }
                        if (message != null) {
                            Box(Modifier.fillMaxWidth().heightIn(max = 116.dp).verticalScroll(rememberScrollState())
                                .padding(horizontal = 16.dp, vertical = 4.dp)) {
                                ManagerNotice("提示", message, false, onDismiss)
                            }
                        }
                        if (!window.tablet && screen.isChat) ChatSwitcher(screen, onSelect)
                        Box(Modifier.fillMaxWidth().weight(1f).testTag("page")) { content(window.layout) }
                    }
                    if (!window.tablet && screen.isMain && section == null) StarNavigation(screen, onSelect)
                }
            }
        }
    }
}
