package io.github.hero476.astrbot.core.design

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF2F6BFF),
    onPrimary = Color.White,
    secondary = Color(0xFF5B6475),
    background = Color(0xFFF6F7FB),
    surface = Color.White,
    onSurface = Color(0xFF1A1C22),
    error = Color(0xFFB3261E),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF8AB4FF),
    onPrimary = Color(0xFF00205A),
    secondary = Color(0xFFB9C2D6),
    background = Color(0xFF121318),
    surface = Color(0xFF1B1D24),
    onSurface = Color(0xFFE4E6ED),
    error = Color(0xFFF2B8B5),
)

@Composable
fun AstrBotTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content,
    )
}
