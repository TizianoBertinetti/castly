package com.personal.castly.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.data.settings.AppTheme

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
    error = ColonRedText,
    onError = ColonBlack,
    errorContainer = ColonRedDark,
    onErrorContainer = ColonWhite
)

private val ColonExtras = CastlyColors(
    bar = SurfaceDark,
    field = SurfaceVariantDark,
    divider = SurfaceVariantDark,
    pressed = SurfaceHighDark,
    primaryPressed = ColonRedDark,
    accentText = ColonRedText,
    headerAccent = ColonRed,
    headerMuted = TextMutedDark,
    fieldBorder = ColonRed,
    muted = TextMutedDark,
    link = ColonRedText,
    okInk = DarkPalette.okInk, okBg = DarkPalette.okBg,
    warnInk = DarkPalette.warnInk, warnBg = DarkPalette.warnBg,
    errInk = ColonRedText, errBg = ColonRedDark,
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
        error = errInk, onError = errBg,
        errorContainer = errBg, onErrorContainer = errInk
    )
}

private fun RawPalette.toExtras(light: Boolean) = CastlyColors(
    bar = sidebar, field = field, divider = line, pressed = hover, primaryPressed = accentPress,
    accentText = accentText, headerAccent = onAccent, headerMuted = onAccent.copy(alpha = 0.8f), fieldBorder = lineStrong, muted = ink3, link = ai,
    okInk = okInk, okBg = okBg, warnInk = warnInk, warnBg = warnBg, errInk = errInk, errBg = errBg,
    isLight = light,
    hasSplitHeader = false
)

private val LightColorScheme = LightPalette.toScheme(light = true)
private val DarkColorScheme = DarkPalette.toScheme(light = false)
private val LightExtras = LightPalette.toExtras(light = true)
private val DarkExtras = DarkPalette.toExtras(light = false)

/** Tema elegido en Ajustes: se observa, así que el cambio se ve al instante. */
@Composable
fun CastlyTheme(
    theme: AppTheme = AppSettings.appTheme.collectAsState().value,
    content: @Composable () -> Unit
) {
    val (scheme, extras) = when (theme) {
        AppTheme.COLON -> ColonColorScheme to ColonExtras
        AppTheme.LIGHT -> LightColorScheme to LightExtras
        AppTheme.DARK -> DarkColorScheme to DarkExtras
    }
    // Las barras del sistema las configura MainActivity según el tema
    CompositionLocalProvider(LocalCastlyColors provides extras) {
        MaterialTheme(
            colorScheme = scheme,
            typography = Typography,
            shapes = CastlyShapes,
            content = content
        )
    }
}
