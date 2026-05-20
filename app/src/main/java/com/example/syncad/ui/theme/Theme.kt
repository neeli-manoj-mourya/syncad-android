package com.example.syncad.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val DarkColorScheme = darkColorScheme(
    primary = PlayerBackground,
    onPrimary = PlayerMutedText,
    secondary = SyncPreparing,
    tertiary = SyncConnected,
    background = PlayerBackground,
    surface = PlayerSurface,
    onBackground = PlayerMutedText,
    onSurface = PlayerMutedText
)

@Composable
fun SyncADTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = DarkColorScheme,
        typography = Typography,
        content = content
    )
}