package com.personal.castly.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.data.settings.AppTheme
import com.personal.castly.data.settings.UiScale

/**
 * Tema rojinegro de Colón: es el original, sin cambios. No usa color dinámico, así la app
 * se ve igual en cualquier celular.
 */
private val ColonColorScheme = darkColorScheme(
    primary = ColonRed,
    onPrimary = ColonWhite,
    primaryContainer = ColonRedDark,
    onPrimaryContainer = ColonWhite,
    secondary = ColonWhite,
    onSecondary = ColonBlack,
    secondaryContainer = SurfaceHighDark,
    onSecondaryContainer = ColonWhite,
    tertiary = ColonRedText,
    onTertiary = ColonBlack,
    background = ColonBlack,
    onBackground = ColonWhite,
    surface = ColonBlack,
    onSurface = ColonWhite,
    surfaceVariant = SurfaceVariantDark,
    onSurfaceVariant = TextMutedDark,
    surfaceContainerLowest = ColonBlack,
    surfaceContainerLow = SurfaceDark,
    surfaceContainer = SurfaceDark,
    surfaceContainerHigh = SurfaceVariantDark,
    surfaceContainerHighest = SurfaceHighDark,
    outline = OutlineDark,
    outlineVariant = OutlineDark,
    surfaceTint = Color.Transparent,
    inverseSurface = ColonWhite,
    inverseOnSurface = ColonBlack,
    inversePrimary = ColonRed,
    error = ColonRedText,
    onError = ColonBlack,
    errorContainer = ColonRedDark,
    onErrorContainer = ColonWhite
)

private val ColonExtras = CastlyColors(
    bar = SurfaceDark,
    field = SurfaceVariantDark,
    divider = OutlineDark,
    primaryPressed = ColonRedDark,
    accentText = ColonRedText,
    headerBg = ColonBlack,
    onHeader = ColonWhite,
    headerAccent = ColonWhite,
    headerMuted = Color(0xFFE0E0E0),
    fieldBorder = ColonRed,
    isLight = false,
    hasSplitHeader = true
)

private fun RawPalette.toScheme(light: Boolean): ColorScheme {
    val base = if (light) lightColorScheme() else darkColorScheme()
    return base.copy(
        primary = accent, onPrimary = onAccent,
        primaryContainer = accentPress, onPrimaryContainer = onAccent,
        secondary = ink, onSecondary = paper,
        secondaryContainer = selectBg, onSecondaryContainer = ink,
        tertiary = accentText, onTertiary = paper,
        background = paper, onBackground = ink,
        surface = paper, onSurface = ink,
        surfaceVariant = panelHead, onSurfaceVariant = ink2,
        surfaceContainerLowest = paper,
        surfaceContainerLow = panel,
        surfaceContainer = panel,
        surfaceContainerHigh = panelHead,
        surfaceContainerHighest = hover,
        outline = lineStrong, outlineVariant = line,
        surfaceTint = Color.Transparent,
        inverseSurface = ink, inverseOnSurface = paper,
        inversePrimary = if (light) Color(0xFF93C5FD) else Color(0xFF1D4ED8),
        error = errInk, onError = errBg,
        errorContainer = errBg, onErrorContainer = errInk
    )
}

private fun RawPalette.toExtras(light: Boolean) = CastlyColors(
    bar = sidebar,
    field = field,
    divider = line,
    primaryPressed = if (light) accentPress else Color(0xFF2B3B52),
    accentText = accentText,
    headerBg = if (light) Color(0xFF2563EB) else Color(0xFF162238),
    onHeader = if (light) onAccent else Color(0xFFF3F7FD),
    headerAccent = if (light) onAccent else accent,
    headerMuted = if (light) Color(0xFFDBEAFE) else Color(0xFFB6C6E0),
    fieldBorder = lineStrong,
    isLight = light,
    hasSplitHeader = false
)

private val LightColorScheme = LightPalette.toScheme(light = true)
private val DarkColorScheme = DarkPalette.toScheme(light = false)
private val LightExtras = LightPalette.toExtras(light = true)
private val DarkExtras = DarkPalette.toExtras(light = false)

private fun systemExtras(scheme: ColorScheme, dark: Boolean) = CastlyColors(
    bar = scheme.surfaceContainer,
    field = scheme.surfaceContainerHigh,
    divider = scheme.outlineVariant,
    primaryPressed = scheme.primary,
    accentText = scheme.primary,
    headerBg = scheme.surfaceContainerHigh,
    onHeader = scheme.onSurface,
    headerAccent = scheme.primary,
    headerMuted = scheme.onSurfaceVariant,
    fieldBorder = scheme.outline,
    isLight = !dark,
    hasSplitHeader = false
)

/** Tema y escala elegidos en Ajustes: se observan, así que el cambio se ve al instante. */
@Composable
fun CastlyTheme(
    theme: AppTheme = AppSettings.appTheme.collectAsState().value,
    uiScale: UiScale = AppSettings.uiScale.collectAsState().value,
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val context = LocalContext.current
    val (scheme, extras) = when (theme) {
        AppTheme.COLON -> ColonColorScheme to ColonExtras
        AppTheme.LIGHT -> LightColorScheme to LightExtras
        AppTheme.DARK -> DarkColorScheme to DarkExtras
        AppTheme.SYSTEM -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val dynamic = if (systemDark) {
                    dynamicDarkColorScheme(context)
                } else {
                    dynamicLightColorScheme(context)
                }.copy(surfaceTint = Color.Transparent)
                dynamic to systemExtras(dynamic, dark = systemDark)
            } else {
                if (systemDark) DarkColorScheme to DarkExtras else LightColorScheme to LightExtras
            }
        }
    }
    val baseDensity = LocalDensity.current
    val scaledDensity = remember(baseDensity, uiScale) {
        if (uiScale.scaleFactor == 1.0f) {
            baseDensity
        } else {
            Density(
                density = baseDensity.density * uiScale.scaleFactor,
                fontScale = baseDensity.fontScale
            )
        }
    }
    // Las barras del sistema las configura MainActivity según el tema
    CompositionLocalProvider(
        LocalCastlyColors provides extras,
        LocalDensity provides scaledDensity
    ) {
        MaterialTheme(
            colorScheme = scheme,
            typography = Typography,
            shapes = CastlyShapes,
            content = content
        )
    }
}
