package com.personal.castly.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.Typeface
import androidx.compose.ui.unit.sp

/** Letra condensada tipo número de camiseta (Roboto Condensed del sistema, no hace falta empaquetarla). */
val CondensedFamily = FontFamily(
    Typeface(android.graphics.Typeface.create("sans-serif-condensed", android.graphics.Typeface.BOLD))
)

/** Títulos de marca: "CASTLY", nombre del TV en el control remoto. */
val BrandTitle = TextStyle(
    fontFamily = CondensedFamily,
    fontWeight = FontWeight.Bold,
    fontSize = 26.sp,
    letterSpacing = 2.sp
)

/** Estilo base para números tabulares en contadores, temporizadores y relojes de reproducción. */
val TabularStyle = TextStyle(fontFeatureSettings = "tnum")

fun TextStyle.tabular(): TextStyle = copy(fontFeatureSettings = "tnum")

val Typography = Typography(
    // Título de pantalla
    titleLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 28.sp,
        letterSpacing = 0.sp
    ),
    // Encabezados de sección o tarjetas destacadas
    titleMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.1.sp
    ),
    // Nombre de sitio en las cards y encabezados compactos
    titleSmall = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.1.sp
    ),
    // URL en la barra del browser
    bodyMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.15.sp
    ),
    // Labels de chips y categorías
    labelSmall = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.5.sp
    )
)
