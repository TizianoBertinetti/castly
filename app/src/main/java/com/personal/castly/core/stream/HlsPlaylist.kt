package com.personal.castly.core.stream

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.net.URI

/**
 * Parser minimo de playlists HLS (RFC 8216) para convertir HLS en un stream continuo.
 * Logica pura, sin red, para poder testearla en JVM.
 */

data class HlsVariant(
    val url: String,
    val bandwidth: Long,
    val height: Int?,
    val codecs: String?,
    val audioGroup: String?,
    /**
     * Playlist del audio, si viene aparte (EXT-X-MEDIA TYPE=AUDIO con URI): se mezcla con el video
     * en el celular. Un grupo sin URI solo describe el audio que ya está en la variante.
     */
    val audioUrl: String? = null,
    val subtitleGroup: String? = null,
    /** El audio aparte elegido está en español (entonces no hacen falta subtítulos). */
    val audioSpanish: Boolean = false
) {
    val separateAudio: Boolean get() = audioUrl != null
}

/** Una pista alternativa del master (EXT-X-MEDIA): audio en otro idioma o subtítulos. */
data class HlsRendition(
    val type: String,
    val groupId: String,
    val name: String?,
    val language: String?,
    val isDefault: Boolean,
    val url: String?,
    /** Subtítulos que solo traducen carteles o frases sueltas (FORCED=YES). */
    val forced: Boolean = false,
    /** Audio que describe la imagen o la comenta. */
    val secondary: Boolean = false,
    val channels: Int? = null
) {
    /** Cómo se identifica para elegirla (ver [AudioOption]). */
    val key: String get() = language?.lowercase()?.takeIf { it.isNotBlank() } ?: name.orEmpty()

    /**
     * Qué tan "nuestra" es la pista: latino > otro español > la que el sitio marca por defecto. La
     * audiodescripción y los subtítulos forzados no se eligen solos aunque estén en español.
     */
    internal val preference: Int get() {
        if (secondary || TrackLanguage.isSecondaryName(name)) return -1
        if (forced || TrackLanguage.isForcedName(name)) return 0
        val spanish = TrackLanguage.spanishLevel(language, name)
        return if (spanish > 0) spanish else if (isDefault) 1 else 0
    }

    /** Cómo se muestra, aclarando lo que la hace distinta. */
    internal fun label(fallback: String): String {
        val shown = TrackLanguage.displayName(name, language, fallback)
        return when {
            type == "AUDIO" && secondary && !TrackLanguage.isSecondaryName(name) -> "$shown (audiodescripción)"
            type == "SUBTITLES" && forced && !TrackLanguage.isForcedName(name) -> "$shown (forzados)"
            else -> shown
        }
    }
}

data class HlsKey(
    val method: String,      // NONE | AES-128 | SAMPLE-AES
    val uri: String?,
    val iv: ByteArray?
)

data class HlsInitMap(
    val url: String,
    val byteRange: LongRange? = null
)

data class HlsSegment(
    val url: String,
    val durationSec: Double,
    val sequence: Long,
    val key: HlsKey?,
    val byteRange: LongRange?,
    val discontinuity: Boolean,
    val initMap: HlsInitMap? = null
)

data class HlsMediaPlaylist(
    val targetDurationSec: Double,
    val mediaSequence: Long,
    val segments: List<HlsSegment>,
    val endList: Boolean,
    /** EXT-X-MAP: segmentos fMP4/CMAF (no concatenables como TS). */
    val initSegmentUrl: String?,
    /** EXT-X-MAP con BYTERANGE (o el init de un video de YouTube, que está al principio del archivo). */
    val initByteRange: LongRange? = null
) {
    val isLive: Boolean get() = !endList
    val isFragmentedMp4: Boolean get() = initSegmentUrl != null || segments.any { it.initMap != null }
    val totalDurationSec: Double get() = segments.sumOf { it.durationSec }
}

object HlsPlaylist {

    fun isMaster(text: String): Boolean = text.contains("#EXT-X-STREAM-INF")

    fun parseRenditions(text: String, baseUrl: String): List<HlsRendition> = text.lineSequence()
        .map { it.trim() }
        .filter { it.startsWith("#EXT-X-MEDIA:") }
        .map { parseAttributes(it.substringAfter(':')) }
        .mapNotNull { a ->
            HlsRendition(
                type = a["TYPE"] ?: return@mapNotNull null,
                groupId = a["GROUP-ID"] ?: return@mapNotNull null,
                name = a["NAME"],
                language = a["LANGUAGE"],
                isDefault = a["DEFAULT"] == "YES",
                url = a["URI"]?.let { resolve(baseUrl, it) },
                forced = a["FORCED"] == "YES",
                secondary = "describes-video" in a["CHARACTERISTICS"].orEmpty() || TrackLanguage.isSecondaryName(a["NAME"]),
                channels = a["CHANNELS"]?.substringBefore('/')?.toIntOrNull()
            )
        }
        .toList()

    /**
     * Una clave por audio distinto del master. La del idioma a secas ("es") queda para la pista que
     * preferimos de ese idioma, así una elección guardada sirve también para otros videos; las demás
     * llevan el nombre ("es|castellano").
     */
    private fun keyedAudios(renditions: List<HlsRendition>): List<Pair<String, HlsRendition>> {
        val distinct = renditions.filter { it.type == "AUDIO" && it.key.isNotBlank() }.distinctBy { audioIdentity(it) }
        val main = distinct.groupBy { it.key }.mapValues { (_, same) -> same.maxByOrNull { it.preference }!! }
        return distinct.map { (if (main[it.key] === it) it.key else audioIdentity(it)) to it }
    }

    private fun audioIdentity(r: HlsRendition): String = "${r.key}|${r.name.orEmpty().lowercase()}"

    private fun pickAudio(group: List<HlsRendition>, keys: Map<String, String>, audioKey: String?): HlsRendition {
        if (audioKey != null) {
            group.firstOrNull { keys[audioIdentity(it)] == audioKey }?.let { return it }
            // Se eligió en otro video ("es|castellano") y este no la tiene: al menos, el mismo idioma
            val language = audioKey.substringBefore('|')
            group.filter { it.key == language }.maxByOrNull { it.preference }?.let { return it }
            // "en" también es "en-us"
            group.filter { it.key.substringBefore('-') == language }.maxByOrNull { it.preference }?.let { return it }
        }
        return group.maxByOrNull { it.preference }!!
    }

    /**
     * @param audioKey el audio que eligió el usuario ([HlsRendition.key]); null = el que mejor nos
     *        queda (latino, otro español, el que el sitio marca por defecto).
     */
    fun parseMaster(text: String, baseUrl: String, audioKey: String? = null): List<HlsVariant> {
        val variants = mutableListOf<HlsVariant>()
        var pendingAttrs: Map<String, String>? = null
        // Por grupo, el audio que mejor nos queda (incluye pistas muxed sin URI y externas)
        val renditions = parseRenditions(text, baseUrl)
        val keys = keyedAudios(renditions).associate { (key, r) -> audioIdentity(r) to key }
        val audioByGroup = renditions.filter { it.type == "AUDIO" }
            .groupBy { it.groupId }
            .mapValues { (_, group) -> pickAudio(group, keys, audioKey) }
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-STREAM-INF:") -> pendingAttrs = parseAttributes(line.substringAfter(':'))
                line.isEmpty() || line.startsWith("#") -> Unit
                pendingAttrs != null -> {
                    val attrs = pendingAttrs
                    variants += HlsVariant(
                        url = resolve(baseUrl, line),
                        bandwidth = attrs["BANDWIDTH"]?.toLongOrNull() ?: 0L,
                        height = attrs["RESOLUTION"]?.substringAfter('x', "")?.toIntOrNull(),
                        codecs = attrs["CODECS"],
                        audioGroup = attrs["AUDIO"],
                        audioUrl = attrs["AUDIO"]?.let { audioByGroup[it]?.url },
                        subtitleGroup = attrs["SUBTITLES"],
                        audioSpanish = (attrs["AUDIO"]?.let { audioByGroup[it]?.preference } ?: 0) >= 2
                    )
                    pendingAttrs = null
                }
            }
        }
        return variants
    }

    /**
     * Elige la mejor variante reproducible por un TV DLNA viejo: hasta 1080p, en H.264 si hay (los
     * TVs de antes de ~2016 no decodifican HEVC) y nunca AV1/VP9, que no entran en un MPEG-TS.
     * El audio aparte ya no es un problema: se mezcla en el celular.
     */
    fun pickVariant(variants: List<HlsVariant>, maxHeight: Int = StreamOptions.DEFAULT_MAX_HEIGHT): HlsVariant? {
        val usable = castableVariants(variants)
        val fitting = usable.filter { (it.height ?: 0) <= maxHeight }
            // Si ninguna entra (pidió 480p y la menor es 720p), la más chica que haya
            .ifEmpty { listOfNotNull(usable.minByOrNull { it.height ?: Int.MAX_VALUE }) }
        val best = fitting.maxByOrNull { it.bandwidth } ?: return null
        if (!needsDolby(best.codecs)) return best
        // El mismo video con audio AAC: un Chromecast y muchos TVs no reproducen Dolby (AC-3 / E-AC-3)
        return fitting.filter { it.height == best.height && it.codecs != null && !needsDolby(it.codecs) }
            .maxByOrNull { it.bandwidth } ?: best
    }

    internal fun needsDolby(codecs: String?): Boolean {
        val c = codecs.orEmpty().lowercase()
        return ("ec-3" in c || "ac-3" in c) && "mp4a" !in c
    }

    /** Las variantes que un TV puede recibir: sin AV1/VP9 y en H.264 si hay. */
    private fun castableVariants(variants: List<HlsVariant>): List<HlsVariant> {
        val castable = variants.filter { v -> UNCASTABLE_CODECS.none { it in v.codecs.orEmpty().lowercase() } }.ifEmpty { variants }
        return castable.filter { v -> v.codecs == null || "avc" in v.codecs.lowercase() }.ifEmpty { castable }
    }

    /** Qué se puede elegir en este master: calidades hasta 1080p, audios y pistas de subtítulos. */
    fun options(text: String, baseUrl: String): StreamOptions {
        val heights = castableVariants(parseMaster(text, baseUrl))
            .mapNotNull { it.height }.filter { it in 1..StreamOptions.DEFAULT_MAX_HEIGHT }.distinct().sortedDescending()
        val renditions = parseRenditions(text, baseUrl)
        val keyed = keyedAudios(renditions)
        val labels = TrackLanguage.uniqueLabels(keyed.map { (_, r) -> r.label("Audio") to r.channels })
        val audios = keyed.mapIndexed { i, (key, _) -> AudioOption(key, labels[i]) }
        val subtitleRenditions = renditions.filter { it.type == "SUBTITLES" && !it.url.isNullOrBlank() }
        val spanishSubs = subtitleRenditions.any { it.preference >= 2 }
        return StreamOptions(heights, audios, spanishSubs, subtitleRenditions.toSubtitleOptions())
    }

    private val UNCASTABLE_CODECS = listOf("av01", "vp09", "vp9", "vp8", "dvh1", "dvhe", "opus")

    fun parseMedia(text: String, baseUrl: String): HlsMediaPlaylist {
        var targetDuration = 6.0
        var mediaSequence = 0L
        var endList = false
        var currentMap: HlsInitMap? = null
        var firstMap: HlsInitMap? = null
        var currentKey: HlsKey? = null
        var pendingDuration: Double? = null
        var pendingRange: LongRange? = null
        var pendingDiscontinuity = false
        var lastRangeEnd = 0L
        val segments = mutableListOf<HlsSegment>()

        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-TARGETDURATION:") ->
                    targetDuration = line.substringAfter(':').toDoubleOrNull() ?: targetDuration
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") ->
                    mediaSequence = line.substringAfter(':').toLongOrNull() ?: 0L
                line.startsWith("#EXT-X-ENDLIST") -> endList = true
                line.startsWith("#EXT-X-DISCONTINUITY") && !line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE") ->
                    pendingDiscontinuity = true
                line.startsWith("#EXT-X-MAP:") -> {
                    val attrs = parseAttributes(line.substringAfter(':'))
                    val uri = attrs["URI"]?.let { resolve(baseUrl, it) }
                    val range = attrs["BYTERANGE"]?.let { spec ->
                        val length = spec.substringBefore('@').toLongOrNull()?.takeIf { it > 0L } ?: return@let null
                        val offset = spec.substringAfter('@', "0").toLongOrNull()?.takeIf { it >= 0L } ?: return@let null
                        offset until offset + length
                    }
                    currentMap = uri?.let { HlsInitMap(it, range) }
                    if (firstMap == null && currentMap != null) firstMap = currentMap
                }
                line.startsWith("#EXT-X-KEY:") -> {
                    val attrs = parseAttributes(line.substringAfter(':'))
                    val method = attrs["METHOD"] ?: "NONE"
                    currentKey = if (method == "NONE") null else HlsKey(
                        method = method,
                        uri = attrs["URI"]?.let { resolve(baseUrl, it) },
                        iv = attrs["IV"]?.let { hexToBytes(it) }
                    )
                }
                line.startsWith("#EXTINF:") ->
                    pendingDuration = line.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: 0.0
                line.startsWith("#EXT-X-BYTERANGE:") -> {
                    val spec = line.substringAfter(':')
                    val length = spec.substringBefore('@').toLongOrNull()?.takeIf { it > 0L }
                    val offset = spec.substringAfter('@', "").toLongOrNull()?.takeIf { it >= 0L } ?: lastRangeEnd
                    if (length != null) {
                        pendingRange = offset until offset + length
                        lastRangeEnd = offset + length
                    } else {
                        pendingRange = null
                    }
                }
                line.isEmpty() || line.startsWith("#") -> Unit
                pendingDuration != null -> {
                    segments += HlsSegment(
                        url = resolve(baseUrl, line),
                        durationSec = pendingDuration,
                        sequence = mediaSequence + segments.size,
                        key = currentKey,
                        byteRange = pendingRange,
                        discontinuity = pendingDiscontinuity,
                        initMap = currentMap
                    )
                    pendingDuration = null
                    pendingRange = null
                    pendingDiscontinuity = false
                }
            }
        }
        return HlsMediaPlaylist(targetDuration, mediaSequence, segments, endList, firstMap?.url, firstMap?.byteRange)
    }

    /** IV por defecto de AES-128: numero de secuencia big-endian en 16 bytes. */
    fun sequenceIv(sequence: Long): ByteArray =
        ByteArray(16).also { iv -> for (i in 0 until 8) iv[15 - i] = (sequence ushr (8 * i)).toByte() }

    private val ATTRIBUTE = Regex("""([A-Z0-9-]+)=("[^"]*"|[^,]*)""")

    internal fun parseAttributes(attrs: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        for (m in ATTRIBUTE.findAll(attrs)) {
            result[m.groupValues[1]] = m.groupValues[2].trim('"')
        }
        return result
    }

    internal fun resolve(base: String, ref: String): String =
        if (ref.startsWith("http://", true) || ref.startsWith("https://", true)) ref
        else runCatching { URI(base).resolve(ref.replace(" ", "%20")).toString() }.getOrElse {
            // Rutas con caracteres que java.net.URI rechaza ("|", "[", "{") y los navegadores aceptan
            base.toHttpUrlOrNull()?.resolve(ref)?.toString() ?: throw IOException("El playlist tiene una dirección que no se puede leer")
        }

    private fun hexToBytes(hex: String): ByteArray? {
        val raw = hex.trim().removePrefix("0x").removePrefix("0X")
        if (raw.isEmpty() || raw.length > 32 || !raw.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return null
        }
        val clean = raw.padStart(32, '0')
        return ByteArray(16) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }
}

/** Convierte renditions de subtítulos (HLS o DASH) en opciones únicas ordenadas por preferencia de idioma. */
internal fun List<HlsRendition>.toSubtitleOptions(): List<SubtitleOption> =
    filter { !it.url.isNullOrBlank() }
        .sortedByDescending { it.preference }
        .distinctBy { it.url }
        .let { tracks ->
            val labels = TrackLanguage.uniqueLabels(tracks.map { it.label("Subtítulos") to null })
            tracks.mapIndexed { i, r -> SubtitleOption(key = r.url!!, label = labels[i], url = r.url, language = r.language) }
        }
