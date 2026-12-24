package com.personal.castly.ui.components

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp

/** Ancho del control remoto cuando queda fijo al costado. */
val REMOTE_PANEL_WIDTH = 380.dp

/** Ancho máximo del contenido: más ancho, los renglones y las tarjetas quedan desparramados. */
val MAX_CONTENT_WIDTH = 1080.dp

@Composable
private fun windowSize(): DpSize {
    val size = LocalWindowInfo.current.containerSize
    return with(LocalDensity.current) { DpSize(size.width.toDp(), size.height.toDp()) }
}

/** Entra la navegación al costado: tablets y celulares acostados. */
@Composable
fun usesSideNavigation(): Boolean = windowSize().width >= 600.dp

/** Entra el control remoto al lado de la página: tablets acostadas. Un celular acostado es ancho pero bajo. */
@Composable
fun fitsRemotePanel(): Boolean = windowSize().let { it.width >= 840.dp && it.height >= 480.dp }

/**
 * El primer hijo va a todo el ancho y el resto se reparte en columnas de al menos [minColumn],
 * cada uno en la que esté más corta. En un celular queda una sola.
 */
@Composable
fun BalancedColumns(modifier: Modifier = Modifier, minColumn: Dp = 400.dp, content: @Composable () -> Unit) {
    BoxWithConstraints(modifier) {
        val columns = (maxWidth / minColumn).toInt().coerceIn(1, 2)
        Layout(content) { measurables, constraints ->
            val width = constraints.maxWidth
            val header = measurables.firstOrNull()?.measure(constraints.copy(minWidth = 0, minHeight = 0))
            val columnWidth = width / columns
            val heights = IntArray(columns) { header?.height ?: 0 }
            val placed = measurables.drop(1).map { item ->
                val column = heights.indices.minBy { heights[it] }
                val placeable = item.measure(constraints.copy(minWidth = columnWidth, maxWidth = columnWidth, minHeight = 0))
                val y = heights[column]
                heights[column] += placeable.height
                Triple(placeable, column * columnWidth, y)
            }
            layout(width, heights.max()) {
                header?.placeRelative(0, 0)
                placed.forEach { (placeable, x, y) -> placeable.placeRelative(x, y) }
            }
        }
    }
}
