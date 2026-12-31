package io.astrbot.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

internal val CompanionScreen.navLabel: String
    get() = when (this) {
        CompanionScreen.CHAT_SETTINGS_PRIVATE -> "私聊"
        CompanionScreen.CHAT_SETTINGS_GROUP -> "群聊"
        CompanionScreen.QQ -> "QQ"
        CompanionScreen.AI -> "模型"
        else -> title
    }

@Composable
internal fun StarHeader(
    screen: CompanionScreen, section: String?, hasUpdate: Boolean,
    onBack: () -> Unit, onSelect: (CompanionScreen) -> Unit,
) {
    val home = screen == CompanionScreen.HOME
    Row(
        Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .padding(start = if (home) 18.dp else 4.dp, end = 8.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (home) {
            ManagerAppLogo(Modifier.size(36.dp))
            Spacer(Modifier.width(10.dp))
        } else {
            IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_back), "返回", Modifier.size(22.dp)) }
        }
        Text(
            section ?: when {
                home -> "伴星"
                screen.isChat -> "会话设置"
                else -> screen.title
            },
            Modifier.weight(1f).semantics { heading() },
            style = if (home) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleLarge,
        )
        if (home) {
            IconButton(onClick = { onSelect(CompanionScreen.UPDATE) }) {
                Box {
                    Icon(painterResource(R.drawable.ic_update), if (hasUpdate) "发现新版本" else "检查更新", Modifier.size(22.dp))
                    if (hasUpdate) Box(Modifier.align(Alignment.TopEnd).size(8.dp).background(MaterialTheme.colorScheme.error, CircleShape))
                }
            }
        }
        if (screen.isMain && screen != CompanionScreen.SETTINGS) {
            IconButton(onClick = { onSelect(CompanionScreen.SETTINGS) }) {
                Icon(painterResource(R.drawable.ic_settings), "设置", Modifier.size(23.dp))
            }
        }
    }
}

@Composable
internal fun StarNavigation(screen: CompanionScreen, onSelect: (CompanionScreen) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surfaceContainerLow) {
        Column {
            HorizontalDivider(color = colors.outlineVariant)
            Row(Modifier.fillMaxWidth().navigationBarsPadding().selectableGroup()) {
                CompanionScreen.phoneDestinations.forEach { tab ->
                    val selected = screen == tab || (tab.isChat && screen.isChat)
                    val tint = if (selected) colors.primary else colors.onSurfaceVariant
                    Column(
                        Modifier.weight(1f).selectable(selected, role = Role.Tab, onClick = {
                            if (!selected) onSelect(tab)
                        }).padding(vertical = 7.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Box(Modifier.size(50.dp, 30.dp)
                            .background(if (selected) colors.primaryContainer else Color.Transparent, CircleShape),
                            contentAlignment = Alignment.Center) {
                            Icon(painterResource(tab.icon), null, Modifier.size(21.dp), tint = tint)
                        }
                        Text(if (tab.isChat) "会话" else tab.navLabel, style = MaterialTheme.typography.labelSmall,
                            textAlign = TextAlign.Center, color = tint,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium)
                    }
                }
            }
        }
    }
}

@Composable
internal fun ChatSwitcher(screen: CompanionScreen, onSelect: (CompanionScreen) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.padding(horizontal = 16.dp).fillMaxWidth().selectableGroup()
        .background(colors.surfaceContainer, MaterialTheme.shapes.large).padding(4.dp)) {
        listOf(CompanionScreen.CHAT_SETTINGS_PRIVATE, CompanionScreen.CHAT_SETTINGS_GROUP).forEach { tab ->
            val active = screen == tab
            Box(Modifier.weight(1f).heightIn(min = 48.dp).clip(MaterialTheme.shapes.medium)
                .background(if (active) colors.primaryContainer else Color.Transparent)
                .selectable(active, role = Role.Tab, onClick = { onSelect(tab) }), contentAlignment = Alignment.Center) {
                Text(if (tab == CompanionScreen.CHAT_SETTINGS_PRIVATE) "好友私聊" else "群聊",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (active) colors.onPrimaryContainer else colors.onSurfaceVariant)
            }
        }
    }
}
