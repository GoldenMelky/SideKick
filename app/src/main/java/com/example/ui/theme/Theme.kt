package com.example.ui.theme

import android.os.Build
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

@Immutable
data class SideKickExtendedColors(
    val success: Color,
    val warning: Color,
    val danger: Color,
    val info: Color,
    val consoleSurface: Color,
    val consoleBorder: Color
)

val LocalSideKickColors = staticCompositionLocalOf {
    SideKickExtendedColors(
        success = StatusGreen,
        warning = StatusAmber,
        danger = StatusRed,
        info = StatusCyan,
        consoleSurface = ObsidianBackground,
        consoleBorder = SlateOutlineVariant
    )
}

private val DarkColorScheme = darkColorScheme(
    primary = CyanPrimary,
    onPrimary = CyanOnPrimary,
    primaryContainer = CyanPrimaryContainer,
    onPrimaryContainer = CyanOnPrimaryContainer,
    secondary = IndigoSecondary,
    onSecondary = IndigoOnSecondary,
    secondaryContainer = IndigoSecondaryContainer,
    onSecondaryContainer = IndigoOnSecondaryContainer,
    tertiary = EmeraldTertiary,
    onTertiary = EmeraldOnTertiary,
    tertiaryContainer = EmeraldTertiaryContainer,
    onTertiaryContainer = EmeraldOnTertiaryContainer,
    error = CoralError,
    onError = CoralOnError,
    errorContainer = CoralErrorContainer,
    onErrorContainer = CoralOnErrorContainer,
    background = ObsidianBackground,
    onBackground = LightTextPrimary,
    surface = ObsidianSurface,
    onSurface = LightTextPrimary,
    surfaceVariant = ObsidianSurfaceContainer,
    onSurfaceVariant = LightTextSecondary,
    surfaceContainerLowest = ObsidianBackground,
    surfaceContainerLow = ObsidianSurfaceLow,
    surfaceContainer = ObsidianSurfaceContainer,
    surfaceContainerHigh = ObsidianSurfaceHigh,
    surfaceContainerHighest = ObsidianSurfaceHighest,
    outline = SlateOutline,
    outlineVariant = SlateOutlineVariant
)

private val LightColorScheme = lightColorScheme(
    primary = LightPrimary,
    onPrimary = LightOnPrimary,
    primaryContainer = LightPrimaryContainer,
    onPrimaryContainer = LightOnPrimaryContainer,
    secondary = LightSecondary,
    onSecondary = LightOnSecondary,
    secondaryContainer = LightSecondaryContainer,
    onSecondaryContainer = LightOnSecondaryContainer,
    tertiary = LightTertiary,
    onTertiary = LightOnTertiary,
    tertiaryContainer = LightTertiaryContainer,
    onTertiaryContainer = LightOnTertiaryContainer,
    error = LightError,
    onError = LightOnError,
    errorContainer = LightErrorContainer,
    onErrorContainer = LightOnErrorContainer,
    background = LightBackground,
    onBackground = DarkTextPrimary,
    surface = LightSurface,
    onSurface = DarkTextPrimary,
    surfaceVariant = LightSurfaceContainer,
    onSurfaceVariant = DarkTextSecondary,
    surfaceContainerLow = LightBackground,
    surfaceContainer = LightSurfaceContainer,
    surfaceContainerHigh = LightSurfaceHigh,
    outline = LightOutline,
    outlineVariant = LightOutlineVariant
)

@Composable
fun SideKickTheme(
    darkTheme: Boolean = true,
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }

    val extendedColors = if (darkTheme) {
        SideKickExtendedColors(
            success = StatusGreen,
            warning = StatusAmber,
            danger = StatusRed,
            info = StatusCyan,
            consoleSurface = ObsidianBackground,
            consoleBorder = SlateOutlineVariant
        )
    } else {
        SideKickExtendedColors(
            success = StatusGreenLight,
            warning = StatusAmberLight,
            danger = StatusRedLight,
            info = StatusCyanLight,
            consoleSurface = LightSurfaceContainer,
            consoleBorder = LightOutlineVariant
        )
    }

    CompositionLocalProvider(LocalSideKickColors provides extendedColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = SideKickTypography,
            shapes = SideKickShapes,
            content = content
        )
    }
}
