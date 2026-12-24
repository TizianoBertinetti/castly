package com.personal.castly.core.stream

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale

/**
 * Subtítulos para el TV. Los TVs DLNA que los aceptan esperan un .srt aparte, anunciado en el DIDL
 * (y en el header CaptionInfo.sec, que es lo que leen los Samsung). Las páginas los dan en WebVTT
 * (un archivo o, en HLS, un playlist de pedazos), SRT, ASS o TTML: todo se pasa a una lista de cues.
 * Bajarlos es cosa de [SubtitleLoader].
 */
object Subtitles {

    data class Cue(val startMs: Long, val endMs: Long, val text: String)

    /** Subtítulos que se siguen publicando mientras se miran. */
    interface LiveSource {
        fun current(): List<Cue>
    }

    /** Subtítulos listos para servir, de dónde salieron (para el informe), idioma y desfase opcional. */
    class Track(
        cues: List<Cue>,
        val source: String,
        val language: String?,
        val shiftMs: Long = 0L,
        /** En vivo las líneas van llegando, con los tiempos en el reloj del propio video. */
        val live: LiveSource? = null
    ) {
        private val fixed = cues
        val cues: List<Cue> get() = live?.current() ?: fixed

        fun withShift(shiftMs: Long): Track = Track(fixed, source, language, shiftMs, live)

        /**
         * El .srt corrido [shiftMs] - [offsetMs]: en HLS cada salto arma un stream nuevo y el TV
         * cuenta desde 0; [shiftMs] permite adelantar o atrasar respecto al audio. Los cues que ya
         * pasaron se descartan.
         */
        fun toSrt(offsetMs: Long = 0): String = formatCues(offsetMs, vtt = false)

        /** Salida WebVTT para navegadores HTML5 (`<track>`). Aplica el mismo desfase que [toSrt]. */
        fun toVtt(offsetMs: Long = 0): String = formatCues(offsetMs, vtt = true)

        private fun formatCues(offsetMs: Long, vtt: Boolean): String = buildString {
            if (vtt) append("WEBVTT\r\n\r\n")
            var n = 1
            for (cue in cues) {
                val start = cue.startMs + shiftMs - offsetMs
                val end = cue.endMs + shiftMs - offsetMs
                if (end <= 0) continue
                val cleaned = cue.text.replace("\r\n", "\n").replace('\r', '\n')
                    .lines().filter { it.isNotBlank() }.joinToString("\r\n")
                val safeText = if (vtt) cleaned.replace("-->", "->") else cleaned
                if (safeText.isEmpty()) continue
                if (!vtt) append(n++).append("\r\n")
                val formatter = if (vtt) ::clockVtt else ::clock
                append(formatter(start.coerceAtLeast(0))).append(" --> ").append(formatter(end)).append("\r\n")
                append(safeText).append("\r\n\r\n")
            }
        }
    }

    const val MIN_OFFSET_MS = -30_000L
    const val MAX_OFFSET_MS = 30_000L

    fun formatOffset(offsetMs: Long): String {
        if (offsetMs == 0L) return "0.0s"
        val tenths = (kotlin.math.abs(offsetMs) + 50L) / 100L
        val sign = if (offsetMs > 0) "+" else "-"
        return String.format(Locale.ROOT, "%s%d.%ds", sign, tenths / 10L, tenths % 10L)
    }

    private val WINDOWS_1252: Charset = Charset.forName("windows-1252")
    private val TIMING = Regex("""((?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3})\s*-->\s*((?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3})""")
    private const val FLASH_MS = 20L
    /** {\an8} y compañía: órdenes de posición que algunos .srt arrastran y el TV muestra como texto. */
    private val POSITION = Regex("""\{\\[^}]*\}""")
    private val NUMERIC_ENTITY = Regex("""&#([xX]?[0-9a-fA-F]+);""")
    private val LINE_BREAK = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
    private val TAGS = Regex(
        """</?(?:c|v|i|b|u|ruby|rt|lang|font)(?:[.\s][^>]*)?>|<\d{1,2}:\d{2}[^>]*>""",
        RegexOption.IGNORE_CASE
    )

    /** Decodifica UTF-8 (con o sin BOM), UTF-16 con BOM o Windows-1252 cuando viene un SRT latino sin UTF-8. */
    fun decodeBytes(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            String(bytes, WINDOWS_1252)
        }
    }

    /** WebVTT, SRT, ASS o TTML: se reconocen por el contenido, no por la extensión. */
    fun parse(text: String): List<Cue> = when {
        TtmlSubtitles.looksLike(text) -> TtmlSubtitles.parse(text)
        AssSubtitles.looksLike(text) -> AssSubtitles.parse(text)
        else -> parseTimed(text)
    }

    private val TIMESTAMP_MAP = Regex("""X-TIMESTAMP-MAP=([^\r\n]+)""")

    /**
     * Con qué momento del video coincide el cero de este pedazo de WebVTT (X-TIMESTAMP-MAP de HLS),
     * en ms del reloj del video; null si no lo dice.
     */
    fun timestampMapMs(text: String): Long? {
        val fields = TIMESTAMP_MAP.find(text.take(2_048))?.groupValues?.get(1)?.split(',') ?: return null
        val pts = fields.firstOrNull { it.trim().startsWith("MPEGTS:") }?.substringAfter(':')?.trim()?.toLongOrNull() ?: return null
        val local = fields.firstOrNull { it.trim().startsWith("LOCAL:") }?.substringAfter(':')?.let { parseClock(it.trim()) } ?: return null
        return pts / 90 - local
    }

    private fun parseTimed(text: String): List<Cue> {
        val cues = ArrayList<Cue>()
        val lines = text.replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n').split('\n')
        // En WebVTT una línea con un espacio es parte del texto (así empiezan muchos automáticos)
        val isVtt = text.trimStart('\uFEFF', ' ', '\n', '\r').startsWith("WEBVTT")
        fun ends(line: String) = if (isVtt) line.isEmpty() else line.isBlank()
        var i = 0
        while (i < lines.size) {
            val trimmed = lines[i].trim()
            if (isMetadataBlock(trimmed)) {
                i++
                while (i < lines.size && lines[i].isNotBlank()) i++
                continue
            }
            val match = TIMING.find(lines[i])
            if (match == null) { i++; continue }
            val start = parseClock(match.groupValues[1])
            val end = parseClock(match.groupValues[2])
            i++
            val body = ArrayList<String>()
            while (i < lines.size && !ends(lines[i]) && TIMING.find(lines[i]) == null) body += cleanLine(lines[i++])
            // Sin renglón en blanco entre medio, el número del subtítulo siguiente quedaba como texto
            if (i < lines.size && TIMING.find(lines[i]) != null && body.lastOrNull()?.trim()?.toIntOrNull() != null) {
                body.removeAt(body.lastIndex)
            }
            val content = body.joinToString("\n").lines().map { it.trimEnd() }.filter { it.isNotBlank() }.joinToString("\n").trim()
            if (start != null && end != null && end > start && content.isNotEmpty()) cues += Cue(start, end, content)
        }
        return unroll(cues)
    }

    /**
     * Los subtítulos automáticos "ruedan": cada cue repite el renglón anterior y entre medio hay otros
     * de 10 ms. En un TV se ve todo duplicado: se deja cada renglón una sola vez.
     */
    private fun unroll(cues: List<Cue>): List<Cue> {
        val flashes = cues.count { it.endMs - it.startMs <= FLASH_MS }
        if (flashes < 3 || flashes * 4 < cues.size) return cues
        val out = ArrayList<Cue>(cues.size / 2)
        var last: String? = null
        for (cue in cues) {
            val fresh = cue.text.lines().dropWhile { it == last }
            if (fresh.isEmpty()) continue
            last = fresh.last()
            out += cue.copy(text = fresh.joinToString("\n"))
        }
        return out
    }


    private fun isMetadataBlock(trimmed: String): Boolean =
        trimmed == "NOTE" || trimmed.startsWith("NOTE ") || trimmed.startsWith("NOTE\t") ||
            trimmed == "STYLE" || trimmed.startsWith("STYLE ") || trimmed.startsWith("STYLE\t") ||
            trimmed == "REGION" || trimmed.startsWith("REGION ") || trimmed.startsWith("REGION\t")

    /** Hueco máximo entre dos mitades de la misma línea, cortada en el borde de un pedazo. */
    private const val SPLIT_GAP_MS = 60L

    /** Une los cues de varios pedazos: los de HLS se repiten entre segmentos y los de MP4 vienen cortados. */
    fun merge(parts: List<List<Cue>>): List<Cue> {
        val out = ArrayList<Cue>()
        val lastByText = HashMap<String, Int>()
        for (cue in parts.flatten().sortedBy { it.startMs }) {
            val idx = lastByText[cue.text]
            if (idx != null && cue.startMs <= out[idx].endMs + SPLIT_GAP_MS) {
                if (cue.endMs > out[idx].endMs) out[idx] = out[idx].copy(endMs = cue.endMs)
            } else {
                lastByText[cue.text] = out.size
                out += cue
            }
        }
        return out
    }

    /** Un bloque de texto sin etiquetas ni líneas vacías. */
    internal fun cleanText(text: String): String =
        text.lines().joinToString("\n") { cleanLine(it) }.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")

    private fun cleanLine(line: String): String =
        line.replace(LINE_BREAK, "\n")
            .replace(TAGS, "")
            .replace(POSITION, "")
            .replace(NUMERIC_ENTITY) { m ->
                val digits = m.groupValues[1]
                val code = if (digits[0] in "xX") digits.drop(1).toIntOrNull(16) else digits.toIntOrNull()
                code?.takeIf(Character::isValidCodePoint)?.let { String(Character.toChars(it)) } ?: m.value
            }
            .replace("&lrm;", "").replace("&rlm;", "")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", " ")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
            .trimEnd()

    private fun parseClock(value: String): Long? {
        val parts = value.replace(',', '.').split(':')
        val secParts = parts.last().split('.')
        val seconds = secParts[0].toLongOrNull() ?: return null
        val ms = secParts.getOrNull(1)?.padEnd(3, '0')?.take(3)?.toLongOrNull() ?: 0L
        val minutes = parts.getOrNull(parts.size - 2)?.toLongOrNull() ?: return null
        val hours = if (parts.size == 3) parts[0].toLongOrNull() ?: return null else 0L
        return ((hours * 60 + minutes) * 60 + seconds) * 1000 + ms
    }

    private fun clock(ms: Long): String = String.format(
        Locale.ROOT, "%02d:%02d:%02d,%03d", ms / 3_600_000, (ms / 60_000) % 60, (ms / 1000) % 60, ms % 1000
    )

    private fun clockVtt(ms: Long): String = String.format(
        Locale.ROOT, "%02d:%02d:%02d.%03d", ms / 3_600_000, (ms / 60_000) % 60, (ms / 1000) % 60, ms % 1000
    )
}
