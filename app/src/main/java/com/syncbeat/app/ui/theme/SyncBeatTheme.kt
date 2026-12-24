package com.syncbeat.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val SyncBeatDarkColors = darkColorScheme(
    primary = Color(0xFF38BDF8),
    onPrimary = Color(0xFF042233),
    secondary = Color(0xFF22C55E),
    onSecondary = Color(0xFF052E16),
    tertiary = Color(0xFFF59E0B),
    background = Color(0xFF0F1117),
    onBackground = Color(0xFFE5E7EB),
    surface = Color(0xFF171A23),
    onSurface = Color(0xFFE5E7EB),
    surfaceVariant = Color(0xFF222634),
    onSurfaceVariant = Color(0xFF9CA3AF),
    error = Color(0xFFEF4444),
    onError = Color(0xFFFFFFFF),
)

@Composable
fun SyncBeatTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = SyncBeatDarkColors,
        content = content,
    )
}
