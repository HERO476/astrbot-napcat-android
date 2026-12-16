package io.github.hero476.astrbot.feature.astrbot

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.hero476.astrbot.core.design.SectionCard

@Composable
fun AstrBotPlaceholderScreen(modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxSize().padding(16.dp)) {
        SectionCard(
            title = "AstrBot",
            subtitle = "Phase 0 占位模块",
        ) {
            Text(
                text = "尚未接入 AstrBot 服务。Phase 0 仅验证 PRoot 最小运行时。",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}
