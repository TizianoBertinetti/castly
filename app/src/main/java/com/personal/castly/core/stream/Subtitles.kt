package com.personal.castly.core.stream

import java.util.Locale

/**
 * Subtítulos para el TV. Los TVs DLNA que los aceptan esperan un .srt aparte, anunciado en el DIDL
 * (y en el header CaptionInfo.sec, que es lo que leen los Samsung). Las páginas los dan en WebVTT
 * (un archivo o, en HLS, un playlist de pedazos) o en SRT: todo se pasa a una lista de cues.
 */
object Subtitles {

    data class Cue(val startMs: Long, val endMs: Long, val text: String)

    /** Subtítulos listos para servir, de dónde salieron (para el informe) y en qué idioma. */
    class Track(val cues: List<Cue>, val source: String, val language: String?) {
        /**
         * El .srt corrido [offsetMs]: en HLS cada salto arma un stream nuevo y el TV cuenta desde 0.
         * Los cues que ya pasaron se descartan.
         */
        fun toSrt(offsetMs: Long = 0): String = buildString {
            var n = 1
            for (cue in cues) {
                val start = cue.startMs - offsetMs
                val end = cue.endMs - offsetMs
                if (end <= 0) continue
                append(n++).append("\r\n")
                append(clock(start.coerceAtLeast(0))).append(" --> ").append(clock(end)).append("\r\n")
                append(cue.text.replace("\n", "\r\n")).append("\r\n\r\n")
            }
        }
    }

    private val TIMING = Regex("""((?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3})\s*-->\s*((?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3})""")
    private val TAGS = Regex("""</?(?:c|v|i|b|u|ruby|rt|lang|font)(?:[.\s][^>]*)?>|<\d{1,2}:\d{2}[^>]*>""")

    /** WebVTT o SRT (se reconocen por las líneas de tiempo, no por la extensión). */
    fun parse(text: String): List<Cue> {
        val cues = ArrayList<Cue>()
        val lines = text.replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n').split('\n')
        var i = 0
        while (i < lines.size) {
            val match = TIMING.find(lines[i])
            if (match == null) { i++; continue }
            val start = parseClock(match.groupValues[1])
            val end = parseClock(match.groupValues[2])
            i++
            val body = StringBuilder()
            while (i < lines.size && lines[i].isNotBlank() && TIMING.find(lines[i]) == null) {
                if (body.isNotEmpty()) body.append('\n')
                body.append(cleanLine(lines[i]))
                i++
            }
            val content = body.toString().trim()
            if (start != null && end != null && end > start && content.isNotEmpty()) cues += Cue(start, end, content)
        }
        return cues
    }

    /** Une los cues de varios pedazos (los de HLS se repiten entre segmentos). */
    fun merge(parts: List<List<Cue>>): List<Cue> =
        parts.flatten().distinctBy { Triple(it.startMs, it.endMs, it.text) }.sortedBy { it.startMs }

    private fun cleanLine(line: String): String =
        line.replace(TAGS, "").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").trimEnd()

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
}
