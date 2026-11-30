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
    /** Línea inferior de encabezado / acción principal presionada. */
    val primaryPressed: Color,
    /** Color legible para texto de acento (etiquetas de sección, links y subtítulos destacados). */
    val accentText: Color,
    /** Fondo de encabezado cuando no usa diagonal dividida. */
    val headerBg: Color,
    /** Texto e íconos principales sobre un encabezado o mini player. */
    val onHeader: Color,
    /** Detalles (punto "en vivo", progreso) sobre un encabezado o mini player. */
    val headerAccent: Color,
    /** Texto secundario sobre un encabezado o mini player. */
    val headerMuted: Color,
    /** Borde de los campos de texto. */
    val fieldBorder: Color,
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
