package com.personal.castly.core.stream

/**
 * Lo que eligió el usuario para un video: calidad, idioma del audio y subtítulos. null = que
 * decida la app (la mejor calidad que entra, el audio en español si hay, subtítulos según Ajustes).
 */
data class StreamChoice(
    /** Altura máxima en líneas (720 = hasta 720p); null = automático. */
    val maxHeight: Int? = null,
    /** [AudioOption.key] del audio elegido; null = automático. */
    val audioKey: String? = null,
    val subtitles: Boolean? = null
)

/** Un audio que se puede elegir: [key] es el idioma ("es", "en") o, si no lo dice, el nombre. */
data class AudioOption(val key: String, val label: String)

/** Lo que ofrece un video para elegir. Vacío en un MP4 suelto (no hay opciones). */
data class StreamOptions(
    /** Calidades disponibles, de mayor a menor. */
    val heights: List<Int> = emptyList(),
    val audios: List<AudioOption> = emptyList(),
    val hasSpanishSubtitles: Boolean = false
) {
    val isEmpty: Boolean get() = heights.size < 2 && audios.size < 2 && !hasSpanishSubtitles

    /** La calidad siguiente más baja que [height], para bajar cuando la tele se traba. */
    fun lowerThan(height: Int): Int? = heights.filter { it < height }.maxOrNull()

    companion object {
        const val DEFAULT_MAX_HEIGHT = 1080
    }
}
