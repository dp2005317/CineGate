package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val CineGateDarkScheme = darkColorScheme(
    primary = CinemaAmber,
    onPrimary = ObsidianBase,
    secondary = CinemaCyan,
    onSecondary = ObsidianBase,
    tertiary = CinemaViolet,
    onTertiary = TextPrimary,
    background = ObsidianBase,
    onBackground = TextPrimary,
    surface = ObsidianSurface,
    onSurface = TextPrimary,
    surfaceVariant = ObsidianElevated,
    onSurfaceVariant = TextSecondary,
    error = CinemaCrimson,
    onError = TextPrimary,
    outline = GlassBorder
)

@Composable
fun CineGateTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = CineGateDarkScheme,
        typography = CineGateTypography,
        content = content
    )
}
