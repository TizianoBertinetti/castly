package com.personal.castly.ui.theme

import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path

/**
 * Fondo "mitad y mitad" como la camiseta: el lado izquierdo rojo cortado en diagonal sobre [base].
 * [topSplit] y [bottomSplit] son la fracción del ancho donde el corte toca el borde de arriba y el de abajo.
 */
fun Modifier.colonSplit(
    base: Color = ColonBlack,
    accent: Color = ColonRed,
    topSplit: Float = 0.62f,
    bottomSplit: Float = 0.38f
): Modifier = drawBehind {
    drawRect(base)
    val path = Path().apply {
        moveTo(0f, 0f)
        lineTo(size.width * topSplit, 0f)
        lineTo(size.width * bottomSplit, size.height)
        lineTo(0f, size.height)
        close()
    }
    drawPath(path, accent)
}

/**
 * Encabezado del tema actual: en Colón la diagonal rojinegra ([colonBase] es el lado oscuro);
 * en Claro y Oscuro, un fondo liso del color de la acción principal. El texto de encima va en `onPrimary`.
 */
@Composable
fun Modifier.themedHeader(
    colonBase: Color = ColonBlack,
    topSplit: Float = 0.62f,
    bottomSplit: Float = 0.38f
): Modifier =
    if (Castly.colors.hasSplitHeader) colonSplit(colonBase, ColonRed, topSplit, bottomSplit)
    else background(MaterialTheme.colorScheme.primary)
