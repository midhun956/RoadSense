package com.roadsense.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import com.roadsense.app.core.model.AppThemeMode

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

val DarkPalette = RoadSensePalette(
    background = RoadSenseColors.BackgroundDark,
    surface = RoadSenseColors.SurfaceDark,
    surfaceElevated = RoadSenseColors.SurfaceElevatedDark,
    border = RoadSenseColors.BorderDark,
    textPrimary = RoadSenseColors.TextPrimaryDark,
    textSecondary = RoadSenseColors.TextSecondaryDark,
    isDark = true
)

val AmoledPalette = RoadSensePalette(
    background = RoadSenseColors.BackgroundAmoled,
    surface = RoadSenseColors.SurfaceAmoled,
    surfaceElevated = RoadSenseColors.SurfaceDark,
    border = RoadSenseColors.BorderAmoled,
    textPrimary = RoadSenseColors.TextPrimaryDark,
    textSecondary = RoadSenseColors.TextSecondaryDark,
    isDark = true
)

val DaylightPalette = RoadSensePalette(
    background = RoadSenseColors.BackgroundDaylight,
    surface = RoadSenseColors.SurfaceDaylight,
    surfaceElevated = RoadSenseColors.SurfaceElevatedDaylight,
    border = RoadSenseColors.BorderDaylight,
    textPrimary = RoadSenseColors.TextPrimaryDaylight,
    textSecondary = RoadSenseColors.TextSecondaryDaylight,
    isDark = false
)

val LocalRoadSensePalette = staticCompositionLocalOf { DarkPalette }

@Composable
fun RoadSenseTheme(
    themeMode: AppThemeMode = AppThemeMode.DARK,
    content: @Composable () -> Unit
) {
    val palette = when (themeMode) {
        AppThemeMode.DARK -> DarkPalette
        AppThemeMode.AMOLED -> AmoledPalette
        AppThemeMode.DAYLIGHT -> DaylightPalette
        AppThemeMode.AUTO -> DarkPalette
    }

    val colorScheme = if (palette.isDark) {
        darkColorScheme(
            primary = palette.accent,
            onPrimary = Color.Black,
            background = palette.background,
            onBackground = palette.textPrimary,
            surface = palette.surface,
            onSurface = palette.textPrimary,
            surfaceVariant = palette.surfaceElevated,
            onSurfaceVariant = palette.textSecondary,
            outline = palette.border,
            error = palette.critical
        )
    } else {
        lightColorScheme(
            primary = palette.accent,
            onPrimary = Color.White,
            background = palette.background,
            onBackground = palette.textPrimary,
            surface = palette.surface,
            onSurface = palette.textPrimary,
            surfaceVariant = palette.surfaceElevated,
            onSurfaceVariant = palette.textSecondary,
            outline = palette.border,
            error = palette.critical
        )
    }

    CompositionLocalProvider(LocalRoadSensePalette provides palette) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = RoadSenseTypography,
            content = content
        )
    }
}
