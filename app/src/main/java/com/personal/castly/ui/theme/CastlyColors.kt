package com.personal.castly.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * Colores que Material 3 no tiene como ranura propia. Se leen con `Castly.colors`;
 * los demás (fondo, texto, acción principal...) se piden a `MaterialTheme.colorScheme`.
 */
class CastlyColors(
    /** Barra inferior y barras. */
    val bar: Color,
    /** Campos de texto (barra de búsqueda). */
    val field: Color,
    /** Divisores. */
    val divider: Color,
    /** Elemento presionado o seleccionado. */
    val pressed: Color,
    /** Acción principal presionada. */
    val primaryPressed: Color,
    /** Rojo usado como texto de acento (títulos de grupo, etiquetas). */
    val accentText: Color,
    /** Detalles (punto "en vivo", progreso) sobre un encabezado: rojo sobre la diagonal de Colón, claro sobre el encabezado liso. */
    val headerAccent: Color,
    /** Texto secundario sobre un encabezado. */
    val headerMuted: Color,
    /** Borde de los campos de texto (Colón lo usa rojo). */
    val fieldBorder: Color,
    /** Texto apagado (más tenue que onSurfaceVariant). */
    val muted: Color,
    /** Foco y vínculos. */
    val link: Color,
    val okInk: Color, val okBg: Color,
    val warnInk: Color, val warnBg: Color,
    val errInk: Color, val errBg: Color,
    /** true solo en Claro: lo usan las barras del sistema y los fondos translúcidos. */
    val isLight: Boolean,
    /** true solo en Colón: encabezados con la diagonal rojinegra. */
    val hasSplitHeader: Boolean
)

internal val LocalCastlyColors: ProvidableCompositionLocal<CastlyColors> =
    staticCompositionLocalOf { error("CastlyColors no está provisto: usá CastlyTheme") }

object Castly {
    val colors: CastlyColors
        @Composable get() = LocalCastlyColors.current
}
