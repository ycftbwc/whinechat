package com.whinechat.designsystem

import android.provider.Settings
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext

private val LightColorScheme = lightColorScheme(
    primary = ConstellationPalette.LightPrimary,
    onPrimary = ConstellationPalette.LightOnPrimary,
    primaryContainer = ConstellationPalette.LightPrimaryContainer,
    onPrimaryContainer = ConstellationPalette.LightOnPrimaryContainer,
    secondary = ConstellationPalette.LightSecondaryText,
    onSecondary = ConstellationPalette.LightSurface,
    tertiary = ConstellationPalette.LightHighlight,
    onTertiary = ConstellationPalette.LightOnHighlight,
    background = ConstellationPalette.LightBackground,
    onBackground = ConstellationPalette.LightText,
    surface = ConstellationPalette.LightSurface,
    onSurface = ConstellationPalette.LightText,
    surfaceVariant = ConstellationPalette.LightSurfaceVariant,
    onSurfaceVariant = ConstellationPalette.LightSecondaryText,
    error = ConstellationPalette.LightError,
    onError = ConstellationPalette.LightOnError,
    errorContainer = ConstellationPalette.LightErrorContainer,
    onErrorContainer = ConstellationPalette.LightOnErrorContainer,
    outline = ConstellationPalette.LightOutline,
    outlineVariant = ConstellationPalette.LightOutline,
)

private val DarkColorScheme = darkColorScheme(
    primary = ConstellationPalette.DarkPrimary,
    onPrimary = ConstellationPalette.DarkOnPrimary,
    primaryContainer = ConstellationPalette.DarkPrimaryContainer,
    onPrimaryContainer = ConstellationPalette.DarkOnPrimaryContainer,
    secondary = ConstellationPalette.DarkSecondaryText,
    onSecondary = ConstellationPalette.DarkBackground,
    tertiary = ConstellationPalette.DarkHighlight,
    onTertiary = ConstellationPalette.DarkOnHighlight,
    background = ConstellationPalette.DarkBackground,
    onBackground = ConstellationPalette.DarkText,
    surface = ConstellationPalette.DarkSurface,
    onSurface = ConstellationPalette.DarkText,
    surfaceVariant = ConstellationPalette.DarkSurfaceVariant,
    onSurfaceVariant = ConstellationPalette.DarkSecondaryText,
    error = ConstellationPalette.DarkError,
    onError = ConstellationPalette.DarkOnError,
    errorContainer = ConstellationPalette.DarkErrorContainer,
    onErrorContainer = ConstellationPalette.DarkOnErrorContainer,
    outline = ConstellationPalette.DarkOutline,
    outlineVariant = ConstellationPalette.DarkOutline,
)

private val MaterialShapes = Shapes(
    small = ConstellationShapes.Field,
    medium = ConstellationShapes.Card,
    large = ConstellationShapes.Card,
)

val LocalConstellationColors = staticCompositionLocalOf { LightExtendedColors }
val LocalReducedMotion = staticCompositionLocalOf { false }

object ConstellationTheme {
    val extendedColors: ConstellationExtendedColors
        @Composable get() = LocalConstellationColors.current

    val reducedMotion: Boolean
        @Composable get() = LocalReducedMotion.current
}

@Composable
fun ConstellationTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    forceReducedMotion: Boolean? = null,
    content: @Composable () -> Unit,
) {
    val colors = if (darkTheme) DarkColorScheme else LightColorScheme
    val extended = if (darkTheme) DarkExtendedColors else LightExtendedColors
    val context = LocalContext.current
    val systemReduced = runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }.getOrDefault(false)
    val reducedMotion = forceReducedMotion ?: systemReduced

    MaterialTheme(
        colorScheme = colors,
        typography = ConstellationTypography,
        shapes = MaterialShapes,
    ) {
        CompositionLocalProvider(
            LocalConstellationColors provides extended,
            LocalReducedMotion provides reducedMotion,
            LocalContentColor provides colors.onSurface,
        ) {
            content()
        }
    }
}
