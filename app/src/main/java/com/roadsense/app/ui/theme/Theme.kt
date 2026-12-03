package com.roadsense.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

@Immutable
data class RoadSensePalette(
    val background: Color,
    val surface: Color,
    val surfaceElevated: Color,
    val border: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val accent: Color = RoadSenseColors.RacingOrange,
    val accentDim: Color = RoadSenseColors.RacingOrangeDim,
    val normal: Color = RoadSenseColors.NormalGreen,
    val warning: Color = RoadSenseColors.WarningYellow,
    val critical: Color = RoadSenseColors.CriticalRed,
    val unknown: Color = RoadSenseColors.UnknownGrey,
    val isDark: Boolean = true
)

val AmoledPalette = RoadSensePalette(
    background = RoadSenseColors.BackgroundAmoled,
    surface = RoadSenseColors.SurfaceAmoled,
    surfaceElevated = RoadSenseColors.SurfaceElevatedAmoled,
    border = RoadSenseColors.BorderAmoled,
    textPrimary = RoadSenseColors.TextPrimaryDark,
    textSecondary = RoadSenseColors.TextSecondaryDark,
    isDark = true
)

val LocalRoadSensePalette = staticCompositionLocalOf { AmoledPalette }

@Composable
fun RoadSenseTheme(content: @Composable () -> Unit) {
    val palette = AmoledPalette
    val colorScheme = darkColorScheme(
        primary = palette.accent,
        onPrimary = Color.Black,
        primaryContainer = palette.surfaceElevated,
        onPrimaryContainer = palette.textPrimary,
        secondaryContainer = palette.surfaceElevated,
        onSecondaryContainer = palette.textPrimary,
        background = palette.background,
        onBackground = palette.textPrimary,
        surface = palette.surface,
        onSurface = palette.textPrimary,
        surfaceVariant = palette.surfaceElevated,
        surfaceDim = palette.background,
        surfaceBright = palette.surfaceElevated,
        surfaceContainerLowest = palette.background,
        surfaceContainerLow = palette.surface,
        surfaceContainer = palette.surface,
        surfaceContainerHigh = palette.surfaceElevated,
        surfaceContainerHighest = palette.surfaceElevated,
        onSurfaceVariant = palette.textSecondary,
        outline = palette.border,
        outlineVariant = palette.border,
        error = palette.critical
    )
    CompositionLocalProvider(LocalRoadSensePalette provides palette) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = RoadSenseTypography,
            content = content
        )
    }
}
