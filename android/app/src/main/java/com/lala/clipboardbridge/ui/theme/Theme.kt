package com.lala.clipboardbridge.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val BridgeColors = lightColorScheme(
    primary = BridgeMint, onPrimary = Color.White,
    primaryContainer = BridgeMintWash, onPrimaryContainer = Color(0xFF124D42),
    secondary = Color(0xFF665A86), onSecondary = Color.White,
    secondaryContainer = BridgeLavender, onSecondaryContainer = Color(0xFF40335C),
    tertiary = Color(0xFF8C5B35), tertiaryContainer = Color(0xFFFFEBD8),
    background = BridgeCanvas, onBackground = BridgeInk,
    surface = Color.White, onSurface = BridgeInk,
    surfaceVariant = Color(0xFFEEF3EF), onSurfaceVariant = Color(0xFF52645D),
    outline = Color(0xFF82928A), outlineVariant = Color(0xFFDCE7DF),
    surfaceContainer = BridgeCanvas, surfaceContainerLow = Color.White,
    surfaceContainerHigh = Color(0xFFEEF3EF)
)

/** Deliberately light across both activities, independent of wallpaper/system dark mode. */
@Composable
fun ClipboardBridgeTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = BridgeColors, typography = Typography, content = content)
}
