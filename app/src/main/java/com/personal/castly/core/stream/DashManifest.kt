package com.personal.castly.core.stream

import com.personal.castly.core.stream.remux.Sidx
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.IOException
import java.io.StringReader
import java.net.URI
import java.time.Instant
import java.time.OffsetDateTime
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Parser mínimo de manifiestos MPEG-DASH (ISO/IEC 23009-1) para convertir streams DASH sin DRM
 * en listas de segmentos compatibles con [HlsStreamer] y el motor de remux MPEG-TS.
 *
 * Lógica pura en JVM para testear sin red ni dependencias de Android.
 */
object DashManifest {

    private const val MAX_DASH_SEGMENTS = 10_000
    private const val LIVE_WINDOW_SEGMENTS = 8
    private const val DEFAULT_SIDX_PROBE_BYTES = 65_536L

    private val DOCTYPE_OR_ENTITY_REGEX = Regex("""<!(?:DOCTYPE|ENTITY)\b""", RegexOption.IGNORE_CASE)
    private val ISO_DURATION_REGEX = Regex(
        """^P(?:(\d+)Y)?(?:(\d+)M)?(?:(\d+)W)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:[.,]\d+)?)S)?)?$"""
    )
    private val UNCASTABLE_CODECS = listOf("av01", "vp09", "vp9", "vp8", "dvh1", "dvhe", "stpp")
    private val UNCASTABLE_AUDIO_CODECS = listOf("opus", "vorbis", "flac")
    private val CASTABLE_AUDIO_CODECS = listOf("mp4a", "ac-3", "ec-3", "mp3", ".mp3")

    internal enum class TrackKind { VIDEO, AUDIO, SUBTITLES, OTHER }

    internal data class SegmentTimelineEntry(
        val t: Long?,
        val d: Long,
        val r: Long
    )

    internal data class SegmentTemplateSpec(
        val timescale: Long?,
        val duration: Long?,
        val startNumber: Long?,
        val presentationTimeOffset: Long,
        val initialization: String?,
        val media: String?,
        val timeline: List<SegmentTimelineEntry>
    )

    internal data class SegmentUrlSpec(
        val media: String?,
        val mediaRange: String?
    )

    internal data class SegmentListSpec(
        val timescale: Long?,
        val duration: Long?,
        val initUrl: String?,
        val initRange: String?,
        val urls: List<SegmentUrlSpec>
    )

    internal data class SegmentBaseSpec(
        val timescale: Long?,
        val initRange: String?,
        val indexRange: String?
    )

    internal data class DashRepresentation(
        val id: String,
        val kind: TrackKind,
        val baseUrl: String,
        val bandwidth: Long,
        val width: Int?,
        val height: Int?,
        val mimeType: String?,
        val codecs: String?,
        val lang: String?,
        val label: String?,
        val isMain: Boolean,
        /** Subtítulos que solo traducen carteles o frases sueltas. */
        val forced: Boolean,
        /** Audio que describe la imagen o la comenta. */
        val secondary: Boolean,
        val drmProtected: Boolean,
        val segmentTemplate: SegmentTemplateSpec?,
        val segmentList: SegmentListSpec?,
        val segmentBase: SegmentBaseSpec?,
        val hasOwnBaseUrl: Boolean
    )

    internal data class DashAudioChoice(
        val key: String,
        val label: String,
        val preference: Int,
        val representation: DashRepresentation
    )

    internal data class DashPeriod(
        val id: String?,
        val startSec: Double,
        val durationSec: Double?,
        val baseUrl: String,
        val representations: List<DashRepresentation>
    )

    internal data class ParsedDash(
        /** De dónde se bajó el manifiesto, sin los BaseURL que declare adentro. */
        val manifestUrl: String,
        val baseUrl: String,
        val isLive: Boolean,
        val mediaPresentationDurationSec: Double?,
        val availabilityStartEpochSec: Double?,
        val timeShiftBufferDepthSec: Double?,
        val minimumUpdatePeriodSec: Double?,
        val periods: List<DashPeriod>
    )

    internal data class SelectedDash(
        val videoPlaylist: HlsMediaPlaylist,
        val audioPlaylist: HlsMediaPlaylist?,
        val audioUrl: String?,
        val variant: HlsVariant,
        val subtitles: List<HlsRendition>,
        val audioSpanish: Boolean
    )

    /** true si el texto arranca con un elemento raíz `<MPD ...>` (descartando HTML o XML ajenos). */
    fun looksLikeDash(text: String): Boolean {
        val sample = text.trimStart('\uFEFF', ' ', '\t', '\r', '\n').take(2048)
        if (sample.isEmpty()) return false
        var pos = 0
        while (pos < sample.length) {
            while (pos < sample.length && sample[pos].isWhitespace()) pos++
            when {
                sample.startsWith("<?", pos) -> {
                    val close = sample.indexOf("?>", pos + 2)
                    if (close < 0) return false
                    pos = close + 2
                }
                sample.startsWith("<!--", pos) -> {
                    val close = sample.indexOf("-->", pos + 4)
                    if (close < 0) return false
                    pos = close + 3
                }
                else -> break
            }
        }
        if (!sample.startsWith("<mpd", pos, ignoreCase = true)) return false
        val after = sample.getOrNull(pos + 4) ?: return false
        return after.isWhitespace() || after == '>' || after == '/'
    }

    /** Convierte duraciones ISO-8601 (`PT1H2M3.5S`, `P1DT12H`, `PT0S`) a segundos. */
    fun parseIsoDuration(raw: String?): Double? {
        val clean = raw?.trim().orEmpty()
        if (clean.isEmpty() || clean == "P" || clean == "PT") return null
        val match = ISO_DURATION_REGEX.matchEntire(clean) ?: return null
        val years = match.groupValues[1].toDoubleOrNull() ?: 0.0
        val months = match.groupValues[2].toDoubleOrNull() ?: 0.0
        val weeks = match.groupValues[3].toDoubleOrNull() ?: 0.0
        val days = match.groupValues[4].toDoubleOrNull() ?: 0.0
        val hours = match.groupValues[5].toDoubleOrNull() ?: 0.0
        val minutes = match.groupValues[6].toDoubleOrNull() ?: 0.0
        val seconds = match.groupValues[7].replace(',', '.').toDoubleOrNull() ?: 0.0
        val totalDays = years * 365.0 + months * 30.0 + weeks * 7.0 + days
        return totalDays * 86_400.0 + hours * 3_600.0 + minutes * 60.0 + seconds
    }

    internal fun parseIsoInstantEpochSec(raw: String?): Double? {
        val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val instant = runCatching { OffsetDateTime.parse(clean).toInstant() }.getOrNull()
            ?: runCatching { Instant.parse(clean) }.getOrNull()
            ?: return null
        return instant.epochSecond.toDouble() + instant.nano.toDouble() / 1_000_000_000.0
    }

    /**
     * Expande placeholders DASH (`$RepresentationID$`, `$Bandwidth$`, `$Number$`, `$Time$`, `$$` y
     * formatos `%0Nd`) en una única pasada para no re-interpretar `$` dentro de los reemplazos.
     */
    fun expandTemplate(
        template: String,
        repId: String,
        bandwidth: Long,
        number: Long,
        time: Long
    ): String {
        val out = StringBuilder(template.length + 16)
        var i = 0
        while (i < template.length) {
            if (template[i] != '$') {
                out.append(template[i++])
                continue
            }
            if (i + 1 < template.length && template[i + 1] == '$') {
                out.append('$')
                i += 2
                continue
            }
            val end = template.indexOf('$', i + 1)
            if (end < 0) {
                out.append(template, i, template.length)
                break
            }
            val token = template.substring(i + 1, end)
            val pctIdx = token.indexOf('%')
            val name = if (pctIdx >= 0) token.substring(0, pctIdx) else token
            val width = if (pctIdx >= 0) parseFormatWidth(token.substring(pctIdx + 1)) else null
            val expanded = when (name) {
                "RepresentationID" -> repId
                "Bandwidth" -> formatNumber(bandwidth, width)
                "Number", "SubNumber" -> formatNumber(number, width)
                "Time" -> formatNumber(time, width)
                else -> "$$token$"
            }
            out.append(expanded)
            i = end + 1
        }
        return out.toString()
    }

    private val FORMAT_WIDTH = Regex("""^0?(\d+)d$""")

    private fun parseFormatWidth(spec: String): Int? {
        val match = FORMAT_WIDTH.matchEntire(spec) ?: return null
        return match.groupValues[1].toIntOrNull()?.coerceIn(1, 20)
    }

    private fun formatNumber(value: Long, width: Int?): String {
        if (width == null) return value.toString()
        val negative = value < 0L
        val digits = kotlin.math.abs(value).toString().padStart(width, '0')
        return if (negative) "-$digits" else digits
    }

    /** Qué calidades (≤ 1080p), audios y subtítulos en español ofrece el MPD. */
    fun options(xml: String, baseUrl: String): StreamOptions {
        val parsed = runCatching { parse(xml, baseUrl) }.getOrNull() ?: return StreamOptions()
        val clearVideo = parsed.periods.flatMap { it.representations }
            .filter { it.kind == TrackKind.VIDEO && !it.drmProtected }
        val usableVideo = castableVideoReps(clearVideo)
        val heights = usableVideo.mapNotNull { it.height }
            .filter { it in 1..StreamOptions.DEFAULT_MAX_HEIGHT }
            .distinct()
            .sortedDescending()
        val audios = firstAudioPeriodChoices(parsed)
            .map { AudioOption(it.key, it.label) }
            .takeIf { it.size > 1 }
            .orEmpty()
        val subs = extractSubtitleRenditions(parsed)
        val spanishSubs = subs.any { it.preference >= 2 }
        return StreamOptions(heights, audios, spanishSubs, subs.toSubtitleOptions())
    }

    internal fun parse(xml: String, baseUrl: String): ParsedDash {
        if (DOCTYPE_OR_ENTITY_REGEX.containsMatchIn(xml)) {
            throw IOException("el manifiesto DASH contiene declaraciones XML no permitidas")
        }
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isXIncludeAware = false
            isExpandEntityReferences = false
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        }
        val doc = try {
            factory.newDocumentBuilder().parse(InputSource(StringReader(xml)))
        } catch (e: Exception) {
            throw IOException("no se pudo leer el manifiesto DASH: ${e.message}", e)
        }
        val mpd = doc.documentElement ?: throw IOException("el manifiesto DASH está vacío")
        if (!mpd.localTag().equals("MPD", ignoreCase = true)) {
            throw IOException("el archivo no es un manifiesto DASH (<MPD>)")
        }

        val type = mpd.attr("type")
        val isLive = type.equals("dynamic", ignoreCase = true)
        val totalDuration = parseIsoDuration(mpd.attr("mediaPresentationDuration"))
        val availabilityStart = parseIsoInstantEpochSec(mpd.attr("availabilityStartTime"))
        val timeShiftDepth = parseIsoDuration(mpd.attr("timeShiftBufferDepth"))
        val minUpdatePeriod = parseIsoDuration(mpd.attr("minimumUpdatePeriod"))
        val mpdBase = resolveBaseElement(baseUrl, mpd)

        val periodElements = mpd.childElements("Period")
        if (periodElements.isEmpty()) throw IOException("el manifiesto DASH no tiene ningún Period")

        // Primera pasada: leer starts y bases explícitos para deducir duraciones faltantes entre períodos
        val explicitStarts = periodElements.map { el -> parseIsoDuration(el.attr("start")) }
        val explicitDurations = periodElements.map { el -> parseIsoDuration(el.attr("duration")) }

        var rollingStart = 0.0
        val periods = ArrayList<DashPeriod>(periodElements.size)
        for ((index, periodEl) in periodElements.withIndex()) {
            val startSec = explicitStarts[index] ?: rollingStart
            val nextStart = explicitStarts.getOrNull(index + 1)
            val durationSec = explicitDurations[index]
                ?: nextStart?.let { (it - startSec).coerceAtLeast(0.0) }
                ?: if (index == periodElements.lastIndex) totalDuration?.let { (it - startSec).coerceAtLeast(0.0) } else null
            if (durationSec != null) rollingStart = startSec + durationSec

            val periodBase = resolveBaseElement(mpdBase, periodEl)
            val periodTpl = parseSegmentTemplate(periodEl.childElement("SegmentTemplate"), base = null)
            val periodList = parseSegmentList(periodEl.childElement("SegmentList"), base = null)
            val periodBaseSeg = parseSegmentBase(periodEl.childElement("SegmentBase"), base = null)

            val reps = ArrayList<DashRepresentation>()
            for (asEl in periodEl.childElements("AdaptationSet")) {
                if (isTrickMode(asEl)) continue
                val asMime = asEl.attr("mimeType")
                val asContentType = asEl.attr("contentType")
                if (asMime?.startsWith("image/", ignoreCase = true) == true ||
                    asContentType.equals("image", ignoreCase = true)
                ) {
                    continue
                }
                val asBase = resolveBaseElement(periodBase, asEl)
                val asDrm = hasDrmContentProtection(asEl)
                val asCodecs = asEl.attr("codecs")
                val asLang = asEl.attr("lang")
                val asLabel = asEl.childElement("Label")?.textContent?.trim()?.takeIf { it.isNotEmpty() }
                    ?: asEl.attr("label")
                val asRoles = asEl.childElements("Role").mapNotNull { it.attr("value")?.lowercase() }
                val asRoleMain = "main" in asRoles
                val asForced = asRoles.any { it == "forced-subtitle" || it == "forced_subtitle" }
                val asSecondary = asRoles.any { it == "description" || it == "commentary" } || describesVideo(asEl)
                val asWidth = asEl.attr("width")?.toIntOrNull()
                val asHeight = asEl.attr("height")?.toIntOrNull()

                val asTpl = parseSegmentTemplate(asEl.childElement("SegmentTemplate"), periodTpl)
                val asList = parseSegmentList(asEl.childElement("SegmentList"), periodList)
                val asSegBase = parseSegmentBase(asEl.childElement("SegmentBase"), periodBaseSeg)

                val repEls = asEl.childElements("Representation")
                for ((repIdx, repEl) in repEls.withIndex()) {
                    val ownBaseEl = repEl.childElements("BaseURL").firstOrNull()
                    val repBase = resolveBaseElement(asBase, repEl)
                    val mime = repEl.attr("mimeType") ?: asMime
                    val codecs = repEl.attr("codecs") ?: asCodecs
                    val kind = classifyKind(asContentType, mime, codecs)
                    if (kind == TrackKind.OTHER) continue
                    val repTpl = parseSegmentTemplate(repEl.childElement("SegmentTemplate"), asTpl)
                    val repList = parseSegmentList(repEl.childElement("SegmentList"), asList)
                    val repSegBase = parseSegmentBase(repEl.childElement("SegmentBase"), asSegBase)
                    val repRoleMain = asRoleMain ||
                        repEl.childElements("Role").any { it.attr("value").equals("main", ignoreCase = true) }
                    val repLabel = repEl.childElement("Label")?.textContent?.trim()?.takeIf { it.isNotEmpty() }
                        ?: repEl.attr("label")
                        ?: asLabel
                    reps += DashRepresentation(
                        id = repEl.attr("id") ?: "rep-$index-$repIdx",
                        kind = kind,
                        baseUrl = repBase,
                        bandwidth = repEl.attr("bandwidth")?.toLongOrNull() ?: 0L,
                        width = repEl.attr("width")?.toIntOrNull() ?: asWidth,
                        height = repEl.attr("height")?.toIntOrNull() ?: asHeight,
                        mimeType = mime,
                        codecs = codecs,
                        lang = repEl.attr("lang") ?: asLang,
                        label = repLabel,
                        isMain = repRoleMain,
                        forced = asForced,
                        secondary = asSecondary || TrackLanguage.isSecondaryName(repLabel),
                        drmProtected = asDrm || hasDrmContentProtection(repEl),
                        segmentTemplate = repTpl,
                        segmentList = repList,
                        segmentBase = repSegBase,
                        hasOwnBaseUrl = ownBaseEl != null
                    )
                }
            }
            periods += DashPeriod(periodEl.attr("id"), startSec, durationSec, periodBase, reps)
        }

        return ParsedDash(
            manifestUrl = baseUrl,
            baseUrl = mpdBase,
            isLive = isLive,
            mediaPresentationDurationSec = totalDuration,
            availabilityStartEpochSec = availabilityStart,
            timeShiftBufferDepthSec = timeShiftDepth,
            minimumUpdatePeriodSec = minUpdatePeriod,
            periods = periods
        )
    }

    internal fun selectAndBuild(
        parsed: ParsedDash,
        choice: StreamChoice = StreamChoice(),
        nowEpochSec: Double = System.currentTimeMillis() / 1000.0,
        fetchIndex: (String, LongRange) -> ByteArray
    ): SelectedDash {
        val activePeriods = if (parsed.isLive) listOf(parsed.periods.last()) else parsed.periods
        val allVideoReps = activePeriods.flatMap { p -> p.representations.filter { it.kind == TrackKind.VIDEO } }
        if (allVideoReps.isEmpty()) throw IOException("el manifiesto DASH no tiene pistas de video")
        if (allVideoReps.all { it.drmProtected }) {
            throw IOException("el video está protegido con DRM y no se puede enviar al TV")
        }

        val allAudioReps = activePeriods.flatMap { p -> p.representations.filter { it.kind == TrackKind.AUDIO } }
        if (allAudioReps.isNotEmpty() && allAudioReps.all { it.drmProtected }) {
            throw IOException("el video está protegido con DRM y no se puede enviar al TV")
        }

        val maxHeight = choice.maxHeight ?: StreamOptions.DEFAULT_MAX_HEIGHT
        val videoSegments = ArrayList<HlsSegment>()
        var videoTargetDuration = 4.0
        var videoFirstInitUrl: String? = null
        var videoFirstInitRange: LongRange? = null
        var chosenPrimaryVideo: DashRepresentation? = null
        var runningVideoSeq = 0L

        val audioSegments = ArrayList<HlsSegment>()
        var audioTargetDuration = 4.0
        var audioFirstInitUrl: String? = null
        var audioFirstInitRange: LongRange? = null
        var chosenPrimaryAudio: DashAudioChoice? = null
        var audioBaseUrl: String? = null
        var runningAudioSeq = 0L

        val multiPeriodVod = !parsed.isLive && activePeriods.size > 1

        // Los avisos suelen ir sin cifrar y la película con DRM: mandar solo los avisos sería engañoso
        val (playable, locked) = activePeriods.filter { p -> p.representations.any { it.kind == TrackKind.VIDEO } }
            .partition { pickVideoRep(it.representations, maxHeight) != null }
        if (!parsed.isLive && locked.sumOf { it.durationSec ?: 0.0 } > playable.sumOf { it.durationSec ?: 0.0 }) {
            throw IOException("el video está protegido con DRM y no se puede enviar al TV")
        }

        for ((periodIdx, period) in activePeriods.withIndex()) {
            val videoRep = pickVideoRep(period.representations, maxHeight) ?: continue
            if (chosenPrimaryVideo == null) chosenPrimaryVideo = videoRep

            val vList = buildSegmentsForRep(
                rep = videoRep,
                period = period,
                isLive = parsed.isLive,
                nowEpochSec = nowEpochSec,
                availabilityStartEpochSec = parsed.availabilityStartEpochSec,
                sequenceStart = if (multiPeriodVod) runningVideoSeq else null,
                markFirstDiscontinuity = periodIdx > 0 && videoSegments.isNotEmpty(),
                fetchIndex = fetchIndex
            )
            videoSegments += vList.segments
            runningVideoSeq = (vList.segments.lastOrNull()?.sequence ?: runningVideoSeq - 1L) + 1L
            videoTargetDuration = maxOf(videoTargetDuration, vList.targetDurationSec)
            if (videoFirstInitUrl == null) {
                videoFirstInitUrl = vList.initSegmentUrl
                videoFirstInitRange = vList.initByteRange
            }

            val audioChoices = buildAudioChoices(period.representations)
            if (audioChoices.isNotEmpty()) {
                val pickedAudio = pickAudioChoice(audioChoices, choice.audioKey)!!
                if (chosenPrimaryAudio == null) {
                    chosenPrimaryAudio = pickedAudio
                    audioBaseUrl = pickedAudio.representation.baseUrl
                }
                val aList = buildSegmentsForRep(
                    rep = pickedAudio.representation,
                    period = period,
                    isLive = parsed.isLive,
                    nowEpochSec = nowEpochSec,
                    availabilityStartEpochSec = parsed.availabilityStartEpochSec,
                    sequenceStart = if (multiPeriodVod) runningAudioSeq else null,
                    markFirstDiscontinuity = periodIdx > 0 && audioSegments.isNotEmpty(),
                    fetchIndex = fetchIndex
                )
                audioSegments += aList.segments
                runningAudioSeq = (aList.segments.lastOrNull()?.sequence ?: runningAudioSeq - 1L) + 1L
                audioTargetDuration = maxOf(audioTargetDuration, aList.targetDurationSec)
                if (audioFirstInitUrl == null) {
                    audioFirstInitUrl = aList.initSegmentUrl
                    audioFirstInitRange = aList.initByteRange
                }
            }
        }

        val primaryVideo = chosenPrimaryVideo ?: throw IOException("el manifiesto DASH no tiene pistas de video compatibles")
        if (videoSegments.isEmpty()) throw IOException("el manifiesto DASH no contiene segmentos de video")

        val videoPlaylist = HlsMediaPlaylist(
            targetDurationSec = videoTargetDuration,
            mediaSequence = videoSegments.first().sequence,
            segments = videoSegments,
            endList = !parsed.isLive,
            initSegmentUrl = videoFirstInitUrl,
            initByteRange = videoFirstInitRange
        )

        val audioPlaylist = if (audioSegments.isNotEmpty()) {
            HlsMediaPlaylist(
                targetDurationSec = audioTargetDuration,
                mediaSequence = audioSegments.first().sequence,
                segments = audioSegments,
                endList = !parsed.isLive,
                initSegmentUrl = audioFirstInitUrl,
                initByteRange = audioFirstInitRange
            )
        } else {
            null
        }

        val audioSpanish = (chosenPrimaryAudio?.preference ?: 0) >= 2
        val subtitleRenditions = extractSubtitleRenditions(parsed)
        val variant = HlsVariant(
            url = primaryVideo.baseUrl,
            bandwidth = primaryVideo.bandwidth,
            height = primaryVideo.height,
            codecs = primaryVideo.codecs,
            audioGroup = null,
            audioUrl = audioBaseUrl,
            subtitleGroup = null,
            audioSpanish = audioSpanish
        )
        return SelectedDash(
            videoPlaylist = videoPlaylist,
            audioPlaylist = audioPlaylist,
            audioUrl = audioBaseUrl,
            variant = variant,
            subtitles = subtitleRenditions,
            audioSpanish = audioSpanish
        )
    }

    private fun pickVideoRep(reps: List<DashRepresentation>, maxHeight: Int): DashRepresentation? {
        val clear = reps.filter { it.kind == TrackKind.VIDEO && !it.drmProtected }
        if (clear.isEmpty()) return null
        val usable = castableVideoReps(clear)
        val fitting = usable.filter { (it.height ?: 0) <= maxHeight }
            .ifEmpty { listOfNotNull(usable.minByOrNull { it.height ?: Int.MAX_VALUE }) }
        return fitting.maxByOrNull { it.bandwidth }
    }

    private fun castableVideoReps(reps: List<DashRepresentation>): List<DashRepresentation> {
        val castable = reps.filter { r ->
            val codecs = r.codecs.orEmpty().lowercase()
            UNCASTABLE_CODECS.none { it in codecs }
        }.ifEmpty { reps }
        return castable.filter { r -> r.codecs == null || "avc" in r.codecs.lowercase() }.ifEmpty { castable }
    }

    private fun firstAudioPeriodChoices(parsed: ParsedDash): List<DashAudioChoice> {
        for (period in parsed.periods) {
            val choices = buildAudioChoices(period.representations)
            if (choices.isNotEmpty()) return choices
        }
        return emptyList()
    }

    private fun buildAudioChoices(reps: List<DashRepresentation>): List<DashAudioChoice> {
        val clear = reps.filter { it.kind == TrackKind.AUDIO && !it.drmProtected }
        if (clear.isEmpty()) return emptyList()
        val castable = clear.filter { r ->
            val c = r.codecs.orEmpty().lowercase()
            UNCASTABLE_AUDIO_CODECS.none { it in c } &&
                (c.isEmpty() || CASTABLE_AUDIO_CODECS.any { it in c })
        }.ifEmpty { clear }

        // Si dentro de un mismo idioma hay varias calidades (ej. 128k y 64k), quedarse con la mejor de cada idioma/etiqueta
        val bestByIdentity = LinkedHashMap<String, DashRepresentation>()
        for (rep in castable) {
            val identity = listOf(
                rep.lang?.lowercase().orEmpty(),
                rep.label?.lowercase().orEmpty(),
                rep.secondary.toString(),
                if (rep.lang.isNullOrBlank() && rep.label.isNullOrBlank()) rep.id else ""
            ).joinToString("|")
            val prev = bestByIdentity[identity]
            // AAC antes que Dolby: un Chromecast y muchos TVs no reproducen AC-3 / E-AC-3
            val dolby = HlsPlaylist.needsDolby(rep.codecs)
            val better = prev == null || when (HlsPlaylist.needsDolby(prev.codecs)) {
                dolby -> rep.bandwidth > prev.bandwidth
                else -> !dolby
            }
            if (better) {
                bestByIdentity[identity] = rep
            }
        }

        fun rawKey(rep: DashRepresentation) = rep.lang?.lowercase()?.takeIf { it.isNotBlank() }
            ?: rep.label?.lowercase()?.takeIf { it.isNotBlank() }
            ?: rep.id

        val tracks = bestByIdentity.values.toList()
        // Igual que en HLS: el idioma a secas es la pista preferida y las demás llevan su nombre
        val main = tracks.groupBy { rawKey(it) }.mapValues { (_, same) -> same.maxByOrNull { audioPreference(it) }!! }
        val labels = TrackLanguage.uniqueLabels(
            tracks.map { rep ->
                val shown = TrackLanguage.displayName(rep.label, rep.lang, "Audio")
                (if (rep.secondary && !TrackLanguage.isSecondaryName(rep.label)) "$shown (audiodescripción)" else shown) to null
            }
        )
        return tracks.mapIndexed { i, rep ->
            val key = rawKey(rep)
            DashAudioChoice(if (main[key] === rep) key else "$key|${labels[i].lowercase()}", labels[i], audioPreference(rep), rep)
        }
    }

    private fun pickAudioChoice(choices: List<DashAudioChoice>, audioKey: String?): DashAudioChoice? =
        choices.firstOrNull { audioKey != null && it.key == audioKey }
            ?: choices.firstOrNull { audioKey != null && it.key == audioKey.substringBefore('|') }
            ?: choices.maxByOrNull { it.preference * 1_000_000L + (it.representation.bandwidth.coerceAtMost(999_999L)) }

    private fun audioPreference(rep: DashRepresentation): Int {
        if (rep.secondary) return -1
        val spanish = TrackLanguage.spanishLevel(rep.lang, rep.label)
        return if (spanish > 0) spanish else if (rep.isMain) 1 else 0
    }

    /** Marca de una pista de subtítulos que vive adentro del manifiesto: `<manifiesto>#castly-sub=<id>`. */
    private const val SUBTITLE_FRAGMENT = "#castly-sub="

    /** (manifiesto, id de la pista) si [url] es una pista de subtítulos de un DASH; si no, null. */
    internal fun subtitleTrackOf(url: String): Pair<String, String>? {
        val at = url.indexOf(SUBTITLE_FRAGMENT).takeIf { it >= 0 } ?: return null
        val id = runCatching { java.net.URLDecoder.decode(url.substring(at + SUBTITLE_FRAGMENT.length), "UTF-8") }.getOrNull() ?: return null
        return url.substring(0, at) to id
    }

    /** Los pedazos de una pista de subtítulos, por período, y cuánto correrlos para que queden en el tiempo del video. */
    internal fun subtitlePlaylists(
        parsed: ParsedDash,
        trackId: String,
        fetchIndex: (String, LongRange) -> ByteArray
    ): List<Pair<HlsMediaPlaylist, Long>> {
        if (parsed.isLive) return emptyList()
        return parsed.periods.mapNotNull { period ->
            val rep = period.representations.firstOrNull { it.kind == TrackKind.SUBTITLES && !it.drmProtected && it.id == trackId }
                ?: return@mapNotNull null
            val playlist = buildSegmentsForRep(rep, period, false, 0.0, null, null, false, fetchIndex)
            val template = rep.segmentTemplate
            val offsetSec = template?.let { it.presentationTimeOffset.toDouble() / (it.timescale ?: 1L).coerceAtLeast(1L) } ?: 0.0
            playlist to ((period.startSec - offsetSec) * 1000).toLong()
        }
    }

    private fun extractSubtitleRenditions(parsed: ParsedDash): List<HlsRendition> {
        val subReps = parsed.periods.flatMap { it.representations }
            .filter { it.kind == TrackKind.SUBTITLES && !it.drmProtected }
        val seen = HashSet<String>()
        val out = ArrayList<HlsRendition>()
        for (rep in subReps) {
            // Un archivo de texto suelto, o una pista en pedazos que arma [SubtitleLoader]
            val inMp4 = rep.mimeType.orEmpty().contains("mp4", ignoreCase = true) ||
                rep.codecs.orEmpty().lowercase().let { "wvtt" in it || "stpp" in it }
            val url = when {
                inMp4 && parsed.isLive -> null
                inMp4 -> parsed.manifestUrl.substringBefore('#') + SUBTITLE_FRAGMENT + java.net.URLEncoder.encode(rep.id, "UTF-8")
                rep.hasOwnBaseUrl && rep.segmentTemplate == null && rep.segmentList == null -> rep.baseUrl
                rep.segmentList != null && rep.segmentList.urls.size == 1 && rep.segmentList.urls[0].media != null ->
                    resolveUrl(rep.baseUrl, rep.segmentList.urls[0].media!!)
                (rep.segmentTemplate?.media != null || rep.segmentList != null) && !parsed.isLive ->
                    parsed.manifestUrl.substringBefore('#') + SUBTITLE_FRAGMENT + java.net.URLEncoder.encode(rep.id, "UTF-8")
                else -> null
            } ?: continue
            if (!seen.add(url)) continue
            out += HlsRendition(
                type = "SUBTITLES",
                groupId = "dash-subs",
                name = rep.label ?: readableLanguageLabel(rep.lang),
                language = rep.lang,
                isDefault = rep.isMain,
                url = url,
                forced = rep.forced
            )
        }
        return out
    }

    private fun buildSegmentsForRep(
        rep: DashRepresentation,
        period: DashPeriod,
        isLive: Boolean,
        nowEpochSec: Double,
        availabilityStartEpochSec: Double?,
        sequenceStart: Long?,
        markFirstDiscontinuity: Boolean,
        fetchIndex: (String, LongRange) -> ByteArray
    ): HlsMediaPlaylist {
        val raw = when {
            rep.segmentTemplate != null && rep.segmentTemplate.timeline.isNotEmpty() ->
                buildFromTimeline(rep, rep.segmentTemplate, period, isLive)
            rep.segmentTemplate != null && rep.segmentTemplate.duration != null ->
                buildFromFixedTemplate(rep, rep.segmentTemplate, period, isLive, nowEpochSec, availabilityStartEpochSec)
            rep.segmentList != null && rep.segmentList.urls.isNotEmpty() ->
                buildFromSegmentList(rep, rep.segmentList, period)
            rep.segmentBase != null || rep.hasOwnBaseUrl ->
                buildFromSegmentBase(rep, rep.segmentBase, fetchIndex)
            else -> throw IOException("la pista DASH ${rep.id} no especifica cómo bajar segmentos")
        }
        if (sequenceStart == null && !markFirstDiscontinuity) return raw
        var seq = sequenceStart ?: raw.mediaSequence
        val adjusted = raw.segments.mapIndexed { idx, seg ->
            seg.copy(
                sequence = if (sequenceStart != null) seq++ else seg.sequence,
                discontinuity = seg.discontinuity || (markFirstDiscontinuity && idx == 0)
            )
        }
        return raw.copy(
            mediaSequence = adjusted.firstOrNull()?.sequence ?: raw.mediaSequence,
            segments = adjusted
        )
    }

    private fun buildFromTimeline(
        rep: DashRepresentation,
        tpl: SegmentTemplateSpec,
        period: DashPeriod,
        isLive: Boolean
    ): HlsMediaPlaylist {
        val timescale = (tpl.timescale ?: 1L).coerceAtLeast(1L)
        val startNumber = tpl.startNumber ?: 1L
        val initUrl = tpl.initialization?.let {
            resolveUrl(rep.baseUrl, expandTemplate(it, rep.id, rep.bandwidth, startNumber, 0L))
        }
        val initMap = initUrl?.let { HlsInitMap(it) }
        val mediaTpl = tpl.media ?: throw IOException("SegmentTemplate sin atributo media en ${rep.id}")
        val seqUsesTime = isLive && mediaTpl.contains("\$Time") && !mediaTpl.contains("\$Number")

        val segments = ArrayList<HlsSegment>()
        var curT = 0L
        var curNum = startNumber
        val periodEndTicks = period.durationSec?.let { (it * timescale).toLong() + tpl.presentationTimeOffset }

        for ((idx, entry) in tpl.timeline.withIndex()) {
            if (entry.d <= 0L) continue
            curT = entry.t ?: curT
            val repeat = if (entry.r >= 0L) {
                entry.r.coerceAtMost((MAX_DASH_SEGMENTS - segments.size).toLong()) + 1L
            } else {
                val nextT = tpl.timeline.getOrNull(idx + 1)?.t ?: periodEndTicks
                val span = if (nextT != null && nextT > curT) nextT - curT else entry.d * 16L
                ceil(span.toDouble() / entry.d.toDouble()).toLong().coerceAtLeast(1L)
            }
            var remaining = repeat
            while (remaining > 0L && segments.size < MAX_DASH_SEGMENTS) {
                val url = resolveUrl(rep.baseUrl, expandTemplate(mediaTpl, rep.id, rep.bandwidth, curNum, curT))
                segments += HlsSegment(
                    url = url,
                    durationSec = entry.d.toDouble() / timescale.toDouble(),
                    sequence = if (seqUsesTime) curT else curNum,
                    key = null,
                    byteRange = null,
                    discontinuity = false,
                    initMap = initMap
                )
                curT += entry.d
                curNum++
                remaining--
            }
            if (segments.size >= MAX_DASH_SEGMENTS) break
        }
        val targetDur = segments.maxOfOrNull { it.durationSec }?.coerceAtLeast(1.0) ?: 4.0
        return HlsMediaPlaylist(
            targetDurationSec = targetDur,
            mediaSequence = segments.firstOrNull()?.sequence ?: startNumber,
            segments = segments,
            endList = !isLive,
            initSegmentUrl = initUrl
        )
    }

    private fun buildFromFixedTemplate(
        rep: DashRepresentation,
        tpl: SegmentTemplateSpec,
        period: DashPeriod,
        isLive: Boolean,
        nowEpochSec: Double,
        availabilityStartEpochSec: Double?
    ): HlsMediaPlaylist {
        val timescale = (tpl.timescale ?: 1L).coerceAtLeast(1L)
        val durTicks = tpl.duration!!.coerceAtLeast(1L)
        val segDurSec = durTicks.toDouble() / timescale.toDouble()
        val startNumber = tpl.startNumber ?: 1L
        val initUrl = tpl.initialization?.let {
            resolveUrl(rep.baseUrl, expandTemplate(it, rep.id, rep.bandwidth, startNumber, 0L))
        }
        val initMap = initUrl?.let { HlsInitMap(it) }
        val mediaTpl = tpl.media ?: throw IOException("SegmentTemplate sin atributo media en ${rep.id}")

        val segments = ArrayList<HlsSegment>()
        if (!isLive) {
            val totalSec = period.durationSec ?: segDurSec
            val count = ceil(totalSec / segDurSec).toInt().coerceIn(1, MAX_DASH_SEGMENTS)
            for (i in 0 until count) {
                val num = startNumber + i
                val timeTicks = i.toLong() * durTicks + tpl.presentationTimeOffset
                val dur = if (i == count - 1) {
                    val tail = totalSec - i * segDurSec
                    if (tail > 0.05 && tail < segDurSec) tail else segDurSec
                } else {
                    segDurSec
                }
                val url = resolveUrl(rep.baseUrl, expandTemplate(mediaTpl, rep.id, rep.bandwidth, num, timeTicks))
                segments += HlsSegment(
                    url = url,
                    durationSec = dur,
                    sequence = num,
                    key = null,
                    byteRange = null,
                    discontinuity = false,
                    initMap = initMap
                )
            }
        } else {
            val edgeIndex = if (period.durationSec == null) {
                0L
            } else {
                floor(period.durationSec / segDurSec).toLong().coerceAtLeast(0L)
            }
            val calculatedEdge = computeLiveEdgeNumber(
                startNumber = startNumber,
                segDurSec = segDurSec,
                period = period,
                nowEpochSec = nowEpochSec,
                availabilityStartEpochSec = availabilityStartEpochSec
            ) ?: (startNumber + edgeIndex)
            val windowEnd = maxOf(startNumber, calculatedEdge)
            val windowStart = (windowEnd - LIVE_WINDOW_SEGMENTS + 1).coerceAtLeast(startNumber)
            for (num in windowStart..windowEnd) {
                val timeTicks = (num - startNumber) * durTicks + tpl.presentationTimeOffset
                val url = resolveUrl(rep.baseUrl, expandTemplate(mediaTpl, rep.id, rep.bandwidth, num, timeTicks))
                segments += HlsSegment(
                    url = url,
                    durationSec = segDurSec,
                    sequence = num,
                    key = null,
                    byteRange = null,
                    discontinuity = false,
                    initMap = initMap
                )
            }
        }

        return HlsMediaPlaylist(
            targetDurationSec = segDurSec.coerceAtLeast(1.0),
            mediaSequence = segments.firstOrNull()?.sequence ?: startNumber,
            segments = segments,
            endList = !isLive,
            initSegmentUrl = initUrl
        )
    }

    private fun computeLiveEdgeNumber(
        startNumber: Long,
        segDurSec: Double,
        period: DashPeriod,
        nowEpochSec: Double,
        availabilityStartEpochSec: Double?
    ): Long? {
        val avail = availabilityStartEpochSec ?: return null
        // presentationTimeOffset corre los tiempos de adentro del video, no cuándo se publica cada pedazo
        val elapsed = (nowEpochSec - avail - period.startSec).coerceAtLeast(0.0)
        return startNumber + floor(elapsed / segDurSec).toLong() - 1L
    }

    private fun buildFromSegmentList(
        rep: DashRepresentation,
        list: SegmentListSpec,
        period: DashPeriod
    ): HlsMediaPlaylist {
        val timescale = (list.timescale ?: 1L).coerceAtLeast(1L)
        val segDurSec = list.duration?.let { it.toDouble() / timescale.toDouble() }
            ?: (period.durationSec ?: 4.0) / maxOf(1, list.urls.size)
        val initRange = parseByteRange(list.initRange)
        val initUrl = list.initUrl?.let { resolveUrl(rep.baseUrl, it) } ?: if (initRange != null) rep.baseUrl else null
        val initMap = initUrl?.let { HlsInitMap(it, initRange) }

        val segments = list.urls.take(MAX_DASH_SEGMENTS).mapIndexed { i, item ->
            val segUrl = item.media?.let { resolveUrl(rep.baseUrl, it) } ?: rep.baseUrl
            val range = parseByteRange(item.mediaRange)
            HlsSegment(
                url = segUrl,
                durationSec = segDurSec,
                sequence = i.toLong(),
                key = null,
                byteRange = range,
                discontinuity = false,
                initMap = initMap
            )
        }
        return HlsMediaPlaylist(
            targetDurationSec = segDurSec.coerceAtLeast(1.0),
            mediaSequence = 0L,
            segments = segments,
            endList = true,
            initSegmentUrl = initUrl,
            initByteRange = initRange
        )
    }

    private fun buildFromSegmentBase(
        rep: DashRepresentation,
        sb: SegmentBaseSpec?,
        fetchIndex: (String, LongRange) -> ByteArray
    ): HlsMediaPlaylist {
        val mediaUrl = rep.baseUrl
        val explicitInit = parseByteRange(sb?.initRange)
        val explicitIndex = parseByteRange(sb?.indexRange)
        val initRange = explicitInit
        val probeRange = explicitIndex ?: run {
            val probeStart = initRange?.let { it.last + 1L } ?: 0L
            probeStart until (probeStart + DEFAULT_SIDX_PROBE_BYTES)
        }
        val indexBytes = fetchIndex(mediaUrl, probeRange)
        val refs = Sidx.parse(indexBytes, probeRange.first)
        if (refs.isEmpty()) throw IOException("el índice DASH (sidx) de ${rep.id} está vacío")

        // Si el MPD no declaró Initialization range, la cabecera ftyp+moov precede al primer segmento
        val effectiveInitRange = initRange ?: run {
            val firstMediaStart = refs.first().range.first
            // Si tampoco dijo dónde está el índice, se buscó desde 0: la cabecera llega hasta el primer segmento
            val end = if (probeRange.first > 0L) minOf(probeRange.first, firstMediaStart) else firstMediaStart
            if (end > 0L) 0L until end else null
        }
        val initMap = HlsInitMap(mediaUrl, effectiveInitRange)
        val segments = refs.take(MAX_DASH_SEGMENTS).mapIndexed { i, ref ->
            HlsSegment(
                url = mediaUrl,
                durationSec = ref.durationSec,
                sequence = i.toLong(),
                key = null,
                byteRange = ref.range,
                discontinuity = false,
                initMap = initMap
            )
        }
        return HlsMediaPlaylist(
            targetDurationSec = refs.maxOf { it.durationSec }.coerceAtLeast(1.0),
            mediaSequence = 0L,
            segments = segments,
            endList = true,
            initSegmentUrl = mediaUrl,
            initByteRange = effectiveInitRange
        )
    }

    private fun parseSegmentTemplate(el: Element?, base: SegmentTemplateSpec?): SegmentTemplateSpec? {
        if (el == null) return base
        val timelineEls = el.childElement("SegmentTimeline")?.childElements("S").orEmpty()
        val timeline = if (timelineEls.isNotEmpty()) {
            timelineEls.mapNotNull { s ->
                val d = s.attr("d")?.toLongOrNull() ?: return@mapNotNull null
                SegmentTimelineEntry(
                    t = s.attr("t")?.toLongOrNull(),
                    d = d,
                    r = s.attr("r")?.toLongOrNull() ?: 0L
                )
            }
        } else {
            base?.timeline.orEmpty()
        }
        return SegmentTemplateSpec(
            timescale = el.attr("timescale")?.toLongOrNull() ?: base?.timescale,
            duration = el.attr("duration")?.toLongOrNull() ?: base?.duration,
            startNumber = el.attr("startNumber")?.toLongOrNull() ?: base?.startNumber,
            presentationTimeOffset = el.attr("presentationTimeOffset")?.toLongOrNull() ?: base?.presentationTimeOffset ?: 0L,
            initialization = el.attr("initialization") ?: base?.initialization,
            media = el.attr("media") ?: base?.media,
            timeline = timeline
        )
    }

    private fun parseSegmentList(el: Element?, base: SegmentListSpec?): SegmentListSpec? {
        if (el == null) return base
        val initEl = el.childElement("Initialization")
        val urls = el.childElements("SegmentURL").map { u ->
            SegmentUrlSpec(u.attr("media"), u.attr("mediaRange"))
        }
        return SegmentListSpec(
            timescale = el.attr("timescale")?.toLongOrNull() ?: base?.timescale,
            duration = el.attr("duration")?.toLongOrNull() ?: base?.duration,
            initUrl = initEl?.attr("sourceURL") ?: base?.initUrl,
            initRange = initEl?.attr("range") ?: base?.initRange,
            urls = urls.ifEmpty { base?.urls.orEmpty() }
        )
    }

    private fun parseSegmentBase(el: Element?, base: SegmentBaseSpec?): SegmentBaseSpec? {
        if (el == null) return base
        val initEl = el.childElement("Initialization")
        return SegmentBaseSpec(
            timescale = el.attr("timescale")?.toLongOrNull() ?: base?.timescale,
            initRange = initEl?.attr("range") ?: base?.initRange,
            indexRange = el.attr("indexRange") ?: base?.indexRange
        )
    }

    internal fun parseByteRange(spec: String?): LongRange? {
        val clean = spec?.trim()?.takeIf { '-' in it } ?: return null
        val start = clean.substringBefore('-').toLongOrNull() ?: return null
        val end = clean.substringAfter('-').toLongOrNull() ?: return null
        if (start < 0L || end < start) return null
        return start..end
    }

    private fun resolveBaseElement(parentUrl: String, el: Element): String {
        var current = parentUrl
        val firstBase = el.childElements("BaseURL").firstOrNull()?.textContent?.trim()?.takeIf { it.isNotEmpty() }
        if (firstBase != null) current = resolveUrl(current, firstBase)
        return current
    }

    internal fun resolveUrl(base: String, ref: String): String {
        return HlsPlaylist.resolve(base, ref.trim())
    }

    private fun classifyKind(contentType: String?, mimeType: String?, codecs: String?): TrackKind {
        val ct = contentType.orEmpty().lowercase()
        val mime = mimeType.orEmpty().lowercase()
        val cod = codecs.orEmpty().lowercase()
        return when {
            ct == "video" -> TrackKind.VIDEO
            ct == "audio" -> TrackKind.AUDIO
            ct == "text" -> TrackKind.SUBTITLES
            "wvtt" in cod || "stpp" in cod -> TrackKind.SUBTITLES
            mime.startsWith("video/") -> TrackKind.VIDEO
            mime.startsWith("audio/") -> TrackKind.AUDIO
            mime == "text/vtt" || mime == "application/x-subrip" || "ttml" in mime || "wvtt" in cod || "stpp" in cod -> TrackKind.SUBTITLES
            "avc" in cod || "hvc" in cod || "hev" in cod || "vp09" in cod || "vp9" in cod || "av01" in cod -> TrackKind.VIDEO
            "mp4a" in cod || "ac-3" in cod || "ec-3" in cod || "opus" in cod || "mp3" in cod -> TrackKind.AUDIO
            else -> TrackKind.OTHER
        }
    }

    private fun hasDrmContentProtection(el: Element): Boolean =
        el.childElements("ContentProtection").any { cp ->
            !cp.attr("value").equals("clear", ignoreCase = true)
        }

    /** Accessibility de audiodescripción: rol "description" o el propósito 1 de la lista de TV-Anytime. */
    private fun describesVideo(el: Element): Boolean =
        el.childElements("Accessibility").any { a ->
            val scheme = a.attr("schemeIdUri").orEmpty().lowercase()
            ("dash:role" in scheme && a.attr("value").equals("description", ignoreCase = true)) ||
                ("audiopurposecs" in scheme && a.attr("value") == "1")
        }

    private fun isTrickMode(el: Element): Boolean =
        el.childElements("EssentialProperty").any {
            it.attr("schemeIdUri").orEmpty().contains("trickmode", ignoreCase = true)
        }

    private fun Element.localTag(): String = localName ?: nodeName.substringAfter(':')

    private fun Element.attr(name: String): String? =
        getAttribute(name).takeIf { it.isNotEmpty() }

    private fun Element.childElements(tag: String? = null): List<Element> {
        val out = ArrayList<Element>()
        var node: Node? = firstChild
        while (node != null) {
            if (node is Element && (tag == null || node.localTag() == tag)) {
                out += node
            }
            node = node.nextSibling
        }
        return out
    }

    private fun Element.childElement(tag: String): Element? {
        var node: Node? = firstChild
        while (node != null) {
            if (node is Element && node.localTag() == tag) return node
            node = node.nextSibling
        }
        return null
    }
}
