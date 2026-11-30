package com.personal.castly.data.history

import android.content.Context
import android.util.Log
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/** Un video que se mandó al TV. */
data class CastHistoryEntry(
    val title: String,
    /** La página donde estaba: para volver a abrirla o, en YouTube/VK, sacar el stream de nuevo. */
    val pageUrl: String?,
    val streamUrl: String,
    val type: StreamType,
    /** Referer/Origin/User-Agent con que se pidió (muchos CDNs no entregan sin ellos). */
    val headers: Map<String, String>,
    val deviceName: String,
    val castAtMs: Long,
    /** Hasta dónde se vio y cuánto dura (0 = no se sabe), para seguir desde ahí. */
    val positionMs: Long = 0,
    val durationMs: Long = 0
) {
    fun toVideoUrl() = VideoUrl(url = streamUrl, type = type, headers = headers, title = title, pageUrl = pageUrl)

    /** Dónde retomarlo, o null si casi no se vio, ya terminó o es un vivo. */
    val resumeAtMs: Long? get() = CastHistory.resumePoint(positionMs, durationMs)

    internal fun sameVideo(pageUrl: String?, streamUrl: String) =
        (pageUrl != null && pageUrl == this.pageUrl) || streamUrl == this.streamUrl
}

/**
 * Los últimos videos mandados al TV, para volver a castearlos sin buscarlos (el último primero) y
 * seguirlos donde quedaron. Se guarda en un archivo de texto: una línea por video, campos
 * separados por tabulador.
 */
object CastHistory {

    private const val TAG = "CastHistory"
    private const val FILE = "historial_de_envios.txt"
    private const val MAX_ENTRIES = 20
    /** Menos que esto visto no vale la pena retomar; a menos de esto del final, ya terminó. */
    private const val MIN_RESUME_MS = 30_000L
    private const val END_MARGIN_MS = 60_000L

    private var file: File? = null
    private val _entries = MutableStateFlow<List<CastHistoryEntry>>(emptyList())
    val entries: StateFlow<List<CastHistoryEntry>> = _entries.asStateFlow()

    fun init(context: Context) {
        file = File(context.filesDir, FILE)
        val text = runCatching { file!!.readText() }.getOrDefault("")
        _entries.value = decode(text)
        // Historiales viejos guardaban cookies: se reescribe el archivo sin ellas
        if (text.contains("cookie\u0002", ignoreCase = true)) save(_entries.value)
    }

    /** "Borrar datos de navegación": el historial no guarda cookies, pero sí qué se vio. */
    @Synchronized
    fun clear() {
        save(emptyList())
    }

    internal fun resumePoint(positionMs: Long, durationMs: Long): Long? =
        positionMs.takeIf { durationMs > 0 && it >= MIN_RESUME_MS && it < durationMs - END_MARGIN_MS }

    /**
     * Guarda un cast que arrancó bien. El mismo video (misma página o stream) sube al principio y
     * conserva hasta dónde se había visto.
     */
    @Synchronized
    fun record(video: VideoUrl, title: String, deviceName: String, now: Long = System.currentTimeMillis()) {
        val previous = _entries.value.firstOrNull { it.sameVideo(video.pageUrl, video.url) }
        // Las URLs resueltas de YouTube vencen: lo que vale es la página
        val entry = CastHistoryEntry(
            title, video.pageUrl, video.url, video.type, video.headers.filterKeys { it.lowercase() in KEPT_HEADERS },
            deviceName, now, previous?.positionMs ?: 0, previous?.durationMs ?: 0
        )
        save(listOf(entry) + _entries.value.filterNot { it === previous })
    }

    /** Hasta dónde se vio (se llama cada tanto durante el cast y al terminar). */
    @Synchronized
    fun updateProgress(pageUrl: String?, streamUrl: String, positionMs: Long, durationMs: Long) {
        val current = _entries.value
        val index = current.indexOfFirst { it.sameVideo(pageUrl, streamUrl) }
        if (index < 0) return
        val old = current[index]
        if (old.positionMs == positionMs && old.durationMs == durationMs) return
        save(current.toMutableList().also { it[index] = old.copy(positionMs = positionMs, durationMs = durationMs) })
    }

    /** Dónde retomar este video, si ya se había visto un pedazo. */
    fun resumeAtFor(video: VideoUrl): Long? =
        _entries.value.firstOrNull { it.sameVideo(video.pageUrl, video.url) }?.resumeAtMs

    @Synchronized
    fun remove(entry: CastHistoryEntry) {
        save(_entries.value - entry)
    }

    private fun save(entries: List<CastHistoryEntry>) {
        val trimmed = entries.take(MAX_ENTRIES)
        _entries.value = trimmed
        val target = file ?: return
        runCatching { target.writeText(encode(trimmed)) }.onFailure { Log.w(TAG, "No se pudo guardar el historial: ${it.message}") }
    }

    // Sin "cookie": quedaban en texto plano en el archivo. Al retomar, UpstreamClient las toma del
    // CookieManager del WebView, así que no hacen falta.
    private val KEPT_HEADERS = setOf("referer", "origin", "user-agent")

    internal fun encode(entries: List<CastHistoryEntry>): String = entries.joinToString("\n") { e ->
        listOf(
            e.castAtMs.toString(), e.title, e.pageUrl.orEmpty(), e.streamUrl, e.type.name, e.deviceName,
            e.headers.entries.joinToString("\u0001") { "${it.key}\u0002${it.value}" },
            e.positionMs.toString(), e.durationMs.toString()
        ).joinToString("\t") { escape(it) }
    }

    internal fun decode(text: String): List<CastHistoryEntry> = text.lines().filter { it.isNotBlank() }.mapNotNull { line ->
        val f = line.split('\t').map { unescape(it) }
        if (f.size < 7) return@mapNotNull null
        CastHistoryEntry(
            title = f[1],
            pageUrl = f[2].ifEmpty { null },
            streamUrl = f[3],
            type = StreamType.entries.firstOrNull { it.name == f[4] } ?: StreamType.UNKNOWN,
            headers = f[6].split('\u0001').filter { '\u0002' in it }.associate { it.substringBefore('\u0002') to it.substringAfter('\u0002') }
                .filterKeys { it.lowercase() in KEPT_HEADERS },
            deviceName = f[5],
            castAtMs = f[0].toLongOrNull() ?: 0L,
            // Las líneas de antes de guardar el progreso tienen 7 campos
            positionMs = f.getOrNull(7)?.toLongOrNull() ?: 0L,
            durationMs = f.getOrNull(8)?.toLongOrNull() ?: 0L
        )
    }

    private fun escape(s: String) = s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")

    private fun unescape(s: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                out.append(when (s[i + 1]) { 't' -> '\t'; 'n' -> '\n'; else -> s[i + 1] })
                i += 2
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }
}
