package com.personal.castly.core.stream

import com.personal.castly.core.stream.convert.Conversion
import java.util.Locale

/**
 * Lo que eligió el usuario para un video: calidad, idioma del audio, pista de subtítulos y desfase.
 * null = que decida la app (la mejor calidad que entra, el audio en español si hay, subtítulos según Ajustes).
 */
data class StreamChoice(
    /** Altura máxima en líneas (720 = hasta 720p); null = automático. */
    val maxHeight: Int? = null,
    /** [AudioOption.key] del audio elegido; null = automático. */
    val audioKey: String? = null,
    val subtitles: Boolean? = null,
    /** URL (`http`/`https` o `content://`) de la pista de subtítulos elegida; null = automático. */
    val subtitleUrl: String? = null,
    /** Etiqueta visible de la pista elegida (útil para archivos locales `.srt`/`.vtt`). */
    val subtitleLabel: String? = null,
    /** Ajuste manual de sincronización de subtítulos en ms (positivo = aparecen más tarde). */
    val subtitleOffsetMs: Long = 0L,
    /** Qué se convierte en el celular para esta TV; se recuerda por TV. */
    val conversion: Conversion = Conversion.NONE
)

/** Un audio que se puede elegir: [key] es el idioma ("es", "en") o, si no lo dice, el nombre. */
data class AudioOption(val key: String, val label: String)

/** Una pista de subtítulos ofrecida por el stream o la página. */
data class SubtitleOption(val key: String, val label: String, val url: String, val language: String? = null)

/** Lo que ofrece un video para elegir. Vacío en un MP4 suelto sin pistas ni subtítulos. */
data class StreamOptions(
    /** Calidades disponibles, de mayor a menor. */
    val heights: List<Int> = emptyList(),
    val audios: List<AudioOption> = emptyList(),
    val hasSpanishSubtitles: Boolean = false,
    val subtitles: List<SubtitleOption> = emptyList()
) {
    val isEmpty: Boolean get() = heights.size < 2 && audios.size < 2 && !hasSpanishSubtitles && subtitles.isEmpty()

    /** La calidad siguiente más baja que [height], para bajar cuando la tele se traba. */
    fun lowerThan(height: Int): Int? = heights.filter { it < height }.maxOrNull()

    companion object {
        const val DEFAULT_MAX_HEIGHT = 1080
    }
}

/** Convierte un código BCP-47 (`es-419`, `en`) en nombre legible en español para chips de audio/subtítulos. */
internal fun readableLanguageLabel(lang: String?): String? {
    val clean = lang?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val display = runCatching {
        val loc = Locale.forLanguageTag(clean)
        loc.getDisplayName(Locale.forLanguageTag("es")).takeIf { it.isNotBlank() && !it.equals(clean, true) }
    }.getOrNull()
    return display?.replaceFirstChar { it.uppercaseChar() } ?: clean.uppercase()
}
