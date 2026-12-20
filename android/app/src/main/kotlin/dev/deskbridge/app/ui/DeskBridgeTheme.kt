package dev.deskbridge.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val MobiDockLightColors = lightColorScheme(
    primary = Color(0xFF1E3A5F),
    onPrimary = Color.White,
    secondary = Color(0xFF2E8B47),
    onSecondary = Color.White,
    background = Color(0xFFF3F6FA),
    onBackground = Color(0xFF0F172A),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFE8EEF5),
    onSurfaceVariant = Color(0xFF334155),
    outline = Color(0xFF94A3B8),
)

private val MobiDockDarkColors = darkColorScheme(
    primary = Color(0xFF60A5FA),
    onPrimary = Color(0xFF0B1220),
    secondary = Color(0xFF4ADE80),
    onSecondary = Color(0xFF0B1220),
    background = Color(0xFF111827),
    onBackground = Color(0xFFF1F5F9),
    surface = Color(0xFF1B2434),
    onSurface = Color(0xFFF1F5F9),
    surfaceVariant = Color(0xFF263349),
    onSurfaceVariant = Color(0xFFE2E8F0),
    outline = Color(0xFF64748B),
)

@Composable
fun MobiDockTheme(darkTheme: Boolean, content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (darkTheme) MobiDockDarkColors else MobiDockLightColors,
        content = content,
    )
}
