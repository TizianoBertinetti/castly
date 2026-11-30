package com.personal.castly.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * Paletas de los temas Claro y Oscuro. Claro conserva el papel y la tinta de Uplifto's Stream
 * Utilities (ui_theme.py, PALETTES "light") y Oscuro es un casi negro neutro; el acento de los
 * dos es el índigo ("ai") en vez del bermellón. Los nombres de los tokens son los de esa fuente.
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
    paper = Color(0xFFF2EEE6), panel = Color(0xFFFCFAF6), panelHead = Color(0xFFF5F1E9),
    sidebar = Color(0xFFE8E2D6), field = Color(0xFFFFFEFB), hover = Color(0xFFECE6DB),
    line = Color(0xFFDED7CA), lineStrong = Color(0xFFC3BAA9),
    ink = Color(0xFF23211D), ink2 = Color(0xFF524C42), ink3 = Color(0xFF605A50),
    accent = Color(0xFF2D4C74), accentPress = Color(0xFF1F3858), accentText = Color(0xFF2D4C74), onAccent = Color(0xFFF6F8FB),
    ai = Color(0xFF2D4C74), selectBg = Color(0xFFDCE3EC),
    okInk = Color(0xFF2E6B45), okBg = Color(0xFFE1EDE2),
    warnInk = Color(0xFF86590D), warnBg = Color(0xFFF6EACB),
    errInk = Color(0xFFA1291E), errBg = Color(0xFFF7E0DB)
)

internal val DarkPalette = RawPalette(
    paper = Color(0xFF0F0F10), panel = Color(0xFF181819), panelHead = Color(0xFF141415),
    sidebar = Color(0xFF181819), field = Color(0xFF1F1F21), hover = Color(0xFF242426),
    line = Color(0xFF2A2A2C), lineStrong = Color(0xFF3A3A3D),
    ink = Color(0xFFEDEDED), ink2 = Color(0xFFB5B5BA), ink3 = Color(0xFF949499),
    accent = Color(0xFF8EA8CB), accentPress = Color(0xFF7690B5), accentText = Color(0xFF8EA8CB), onAccent = Color(0xFF0E1624),
    ai = Color(0xFF8EA8CB), selectBg = Color(0xFF2B3646),
    okInk = Color(0xFF8DC29C), okBg = Color(0xFF1E2B22),
    warnInk = Color(0xFFDDB35F), warnBg = Color(0xFF30281A),
    errInk = Color(0xFFEC8D7C), errBg = Color(0xFF3A211C)
)
