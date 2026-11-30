package com.personal.castly.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * Paletas modernas de los temas Claro (gris mineral + cobalto) y Oscuro (grafito azulado + azul luminoso).
 */
internal class RawPalette(
    val paper: Color, val panel: Color, val panelHead: Color, val sidebar: Color, val field: Color,
    val hover: Color, val line: Color, val lineStrong: Color,
    val ink: Color, val ink2: Color, val ink3: Color,
    val accent: Color, val accentPress: Color, val accentText: Color, val onAccent: Color,
    val ai: Color, val selectBg: Color,
    val okInk: Color, val okBg: Color, val warnInk: Color, val warnBg: Color,
    val errInk: Color, val errBg: Color
)

internal val LightPalette = RawPalette(
    paper = Color(0xFFF6F7FA), panel = Color(0xFFFFFFFF), panelHead = Color(0xFFEDF0F7),
    sidebar = Color(0xFFFFFFFF), field = Color(0xFFEFF2F8), hover = Color(0xFFE1E6F0),
    line = Color(0xFFE2E6F0), lineStrong = Color(0xFFC8D0E0),
    ink = Color(0xFF151923), ink2 = Color(0xFF566074), ink3 = Color(0xFF6B758A),
    accent = Color(0xFF2563EB), accentPress = Color(0xFF1D4ED8), accentText = Color(0xFF1D4ED8), onAccent = Color(0xFFFFFFFF),
    ai = Color(0xFF2563EB), selectBg = Color(0xFFE0EAFF),
    okInk = Color(0xFF15803D), okBg = Color(0xFFDCFCE7),
    warnInk = Color(0xFFB45309), warnBg = Color(0xFFFEF3C7),
    errInk = Color(0xFFDC2626), errBg = Color(0xFFFEE2E2)
)

internal val DarkPalette = RawPalette(
    paper = Color(0xFF0B0E14), panel = Color(0xFF141923), panelHead = Color(0xFF1D2432),
    sidebar = Color(0xFF10141D), field = Color(0xFF19202D), hover = Color(0xFF273145),
    line = Color(0xFF252E3F), lineStrong = Color(0xFF39465E),
    ink = Color(0xFFEEF2F8), ink2 = Color(0xFF9BA7BE), ink3 = Color(0xFF7D8AA3),
    accent = Color(0xFF60A5FA), accentPress = Color(0xFF3B82F6), accentText = Color(0xFF7AB8FF), onAccent = Color(0xFF09111F),
    ai = Color(0xFF60A5FA), selectBg = Color(0xFF1A2B45),
    okInk = Color(0xFF4ADE80), okBg = Color(0xFF143020),
    warnInk = Color(0xFFFBBF24), warnBg = Color(0xFF332610),
    errInk = Color(0xFFF87171), errBg = Color(0xFF3B1A1D)
)
