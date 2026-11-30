package com.personal.castly.core.sniffer

/**
 * Representa una URL de video detectada por el sniffer.
 *
 * @param url URL del manifiesto o archivo de video
 * @param type Tipo de stream detectado
 * @param headers Headers HTTP originales de la petición (críticos para CDNs con validación de Referer/Cookie)
 * @param sourceFrame URL del frame donde se detectó (útil para debug)
 * @param title Título de la página, se completa al castear (lo muestran el TV y el mini player)
 * @param pageUrl Página abierta en el navegador al castear (para el informe del cast)
 * @param split video y audio por separado (YouTube en 720p/1080p): se mezclan en el celular
 * @param subtitles subtítulos que ofrece la página, para mandarlos al TV
 */
data class VideoUrl(
    val url: String,
    val type: StreamType,
    val headers: Map<String, String> = emptyMap(),
    val sourceFrame: String? = null,
    val title: String? = null,
    val pageUrl: String? = null,
    val split: SplitStreams? = null,
    val subtitles: List<SubtitleTrack> = emptyList()
) {
    /** URL limpia sin query params de tracking para mostrar en la UI */
    val displayUrl: String get() = url.substringBefore('?').takeLast(60)
}

enum class StreamType {
    HLS,    // .m3u8 — HTTP Live Streaming (Apple, más común)
    DASH,   // .mpd — MPEG-DASH
    MP4,    // Archivo MP4 directo
    WEBSOCKET, // MPEG-TS por un WebSocket (players JSMpeg que dibujan en un <canvas>)
    UNKNOWN // Detectado por heurística pero sin extensión clara
}

/**
 * Video y audio en archivos separados, como los da YouTube en las calidades altas (DASH): cada uno
 * es un MP4 fragmentado con su init y su índice (sidx) en los rangos dados.
 */
data class SplitStreams(
    val video: Part,
    val audio: Part?,
    /** Todas las calidades que se pueden elegir (de mayor a menor) y todos los audios. */
    val videoOptions: List<Part> = listOf(video),
    val audioOptions: List<Part> = listOfNotNull(audio)
) {
    /**
     * @param height altura (calidad), [key] idioma o nombre del audio ([label] para mostrarlo).
     */
    data class Part(
        val url: String,
        val initRange: LongRange,
        val indexRange: LongRange,
        val height: Int? = null,
        val key: String? = null,
        val label: String? = null
    )

    /** Con la calidad y el audio elegidos ([maxHeight] y [audioKey] null = los de por defecto). */
    fun choose(maxHeight: Int?, audioKey: String?): SplitStreams {
        val pickedVideo = maxHeight?.let { max ->
            videoOptions.filter { (it.height ?: 0) <= max }.maxByOrNull { it.height ?: 0 }
                ?: videoOptions.minByOrNull { it.height ?: 0 }
        } ?: video
        val pickedAudio = audioKey?.let { key -> audioOptions.firstOrNull { it.key == key } } ?: audio
        return copy(video = pickedVideo, audio = pickedAudio)
    }
}

/** Subtítulos de un video (.vtt o .srt). */
data class SubtitleTrack(val url: String, val language: String? = null, val label: String? = null) {
    /** Latino > otro español > el resto, para elegir cuál mandar al TV. */
    val preference: Int get() {
        val text = listOfNotNull(language, label, url.substringBefore('?').substringAfterLast('/')).joinToString(" ").lowercase()
        val spanish = Regex("""(^|[^a-z])(es|spa)([^a-z]|$)""").containsMatchIn(text) ||
            listOf("españ", "espan", "latino", "castellano").any { it in text }
        return when {
            spanish && ("latin" in text || "419" in text || "es-mx" in text || "es-ar" in text) -> 3
            spanish -> 2
            else -> 0
        }
    }
}
