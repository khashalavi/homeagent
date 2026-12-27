package dev.homeagent.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Light = lightColorScheme(
    primary = Color(0xFF1D4E89),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD5E3F7),
    onPrimaryContainer = Color(0xFF0B2545),
    secondary = Color(0xFF3D5066),
    secondaryContainer = Color(0xFFDDE5EE),
    onSecondaryContainer = Color(0xFF1B2733),
    background = Color(0xFFF6F8FA),
    onBackground = Color(0xFF17202A),
    surface = Color(0xFFF6F8FA),
    onSurface = Color(0xFF17202A),
    surfaceContainer = Color(0xFFEBEFF4),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFE3E9F0),
    surfaceContainerHighest = Color(0xFFDCE3EB),
    surfaceVariant = Color(0xFFDCE3EB),
    onSurfaceVariant = Color(0xFF4A5765),
    outline = Color(0xFF6B7988),
    outlineVariant = Color(0xFFC3CCD6),
)

private val Dark = darkColorScheme(
    primary = Color(0xFF9CC4F5),
    onPrimary = Color(0xFF0B2545),
    primaryContainer = Color(0xFF1D3F66),
    onPrimaryContainer = Color(0xFFD5E3F7),
    secondary = Color(0xFFB4C4D6),
    secondaryContainer = Color(0xFF2A3542),
    onSecondaryContainer = Color(0xFFDDE5EE),
    background = Color(0xFF0E1318),
    onBackground = Color(0xFFE4E9EE),
    surface = Color(0xFF0E1318),
    onSurface = Color(0xFFE4E9EE),
    surfaceContainer = Color(0xFF182028),
    surfaceContainerLow = Color(0xFF151C23),
    surfaceContainerHigh = Color(0xFF212B35),
    surfaceContainerHighest = Color(0xFF2B3641),
    surfaceVariant = Color(0xFF2B3641),
    onSurfaceVariant = Color(0xFFA9B5C1),
    outline = Color(0xFF7F8D9B),
    outlineVariant = Color(0xFF3A4652),
)

@Composable
fun HomeAgentTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
}
