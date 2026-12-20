package dev.deskbridge.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DeskBridgeDarkColors = darkColorScheme(
    primary = Color(0xFF2563EB),
    onPrimary = Color.White,
    secondary = Color(0xFF38BDF8),
    onSecondary = Color(0xFF0B0E14),
    background = Color(0xFF0B0E14),
    onBackground = Color(0xFFE6ECF5),
    surface = Color(0xFF141A26),
    onSurface = Color(0xFFE6ECF5),
    surfaceVariant = Color(0xFF1E293B),
    onSurfaceVariant = Color(0xFF94A3B8),
    outline = Color(0xFF334155),
)

@Composable
fun DeskBridgeTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DeskBridgeDarkColors,
        content = content,
    )
}
