package com.personal.castly.core.sniffer

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Registro de los últimos pedidos de la página, para el modo diagnóstico: cuando un sitio no
 * levanta el video, permite ver (y copiar) qué pidió realmente el player.
 */
object RequestLog {

    enum class Source(val label: String) { PAGE("página"), FRAME("iframe"), WORKER("worker"), SCRIPT("script") }

    data class Entry(
        val timeMs: Long,
        val url: String,
        val source: Source,
        val blocked: Boolean = false,
        /** El detector lo tomó como video. */
        val detected: Boolean = false,
        val note: String? = null
    ) {
        /** Pedido que podría ser parte de un stream aunque el detector no lo haya reconocido. */
        val looksLikeMedia: Boolean
            get() = detected || MEDIA_HINTS.any { url.lowercase().contains(it) }
    }

    private const val CAPACITY = 400
    private val MEDIA_HINTS = listOf(
        "m3u8", ".mpd", ".mp4", ".ts?", ".ts", ".m4s", ".aac", "playlist", "manifest", "chunk", "segment",
        "/hls", "/live", "stream", "/dash", ".txt", "index.", "master", "embed", "player", "source"
    )

    private val entries = ArrayDeque<Entry>(CAPACITY)

    @Volatile
    var enabled = false

    fun add(entry: Entry) {
        if (!enabled) return
        synchronized(entries) {
            if (entries.size == CAPACITY) entries.removeFirst()
            entries.addLast(entry)
        }
    }

    fun snapshot(): List<Entry> = synchronized(entries) { entries.toList() }

    fun clear() = synchronized(entries) { entries.clear() }

    /** Texto para pegar en un mensaje: lo más reciente primero. */
    fun export(entries: List<Entry>, pageUrl: String?): String {
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.ROOT)
        return buildString {
            appendLine("Castly · diagnóstico de ${pageUrl ?: "?"}")
            entries.asReversed().forEach { e ->
                val flags = listOfNotNull(
                    "VIDEO".takeIf { e.detected },
                    "BLOQUEADO".takeIf { e.blocked },
                    e.note
                ).joinToString(" ")
                appendLine("${fmt.format(Date(e.timeMs))} [${e.source.label}] ${if (flags.isEmpty()) "" else "$flags "}${e.url}")
            }
        }
    }
}
