package com.personal.castly.data.history

import android.content.Context
import android.util.Log
import com.personal.castly.core.resolver.PageVideoResolver
import com.personal.castly.data.backup.BackupContent
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors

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
    val durationMs: Long = 0,
    /** Página del próximo capítulo, para que "Seguir viendo" también siga con la serie. */
    val nextPage: String? = null
) {
    fun toVideoUrl() = VideoUrl(
        url = streamUrl, type = type, headers = headers, title = title, pageUrl = pageUrl, nextPage = nextPage
    )

    /** Dónde retomarlo, o null si casi no se vio, ya terminó o es un vivo. */
    val resumeAtMs: Long? get() = CastHistory.resumePoint(positionMs, durationMs)

    internal fun sameVideo(pageUrl: String?, streamUrl: String) =
        CastHistory.sameVideo(pageUrl, streamUrl, this.pageUrl, this.streamUrl)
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

    private val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, "cast-history-io").apply { isDaemon = true } }
    private var file: File? = null
    private var writeVersion = 0L
    private val _entries = MutableStateFlow<List<CastHistoryEntry>>(emptyList())
    val entries: StateFlow<List<CastHistoryEntry>> = _entries.asStateFlow()

    fun init(context: Context) {
        val target = File(context.filesDir, FILE)
        synchronized(this) {
            file = target
        }
        ioExecutor.execute {
            val text = runCatching { target.takeIf { it.exists() }?.readText().orEmpty() }.getOrDefault("")
            val decoded = decode(text)
            val shouldMigrate = synchronized(this@CastHistory) {
                if (writeVersion != 0L) false
                else {
                    _entries.value = decoded
                    text.contains("cookie\u0002", ignoreCase = true)
                }
            }
            // Historiales viejos guardaban cookies: se reescribe el archivo sin ellas
            if (shouldMigrate) writeAtomically(target, encode(decoded))
        }
    }

    internal fun isSpecificPageUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return true
        return uri.rawPath.orEmpty().trimEnd('/').isNotEmpty() ||
            !uri.rawQuery.isNullOrEmpty() ||
            !uri.rawFragment.isNullOrEmpty()
    }

    /**
     * Si dos direcciones son el mismo video. El stream suele traer un token que cambia cada vez, así que
     * manda la página; si la página es la portada del sitio, se compara el stream sin el token.
     */
    internal fun sameVideo(pageA: String?, streamA: String, pageB: String?, streamB: String): Boolean {
        if (streamA == streamB) return true
        val keyA = PageVideoResolver.videoKey(pageA)
        val keyB = PageVideoResolver.videoKey(pageB)
        if (keyA != null || keyB != null) return keyA == keyB
        if (pageA == null || pageA != pageB) return false
        if (isSpecificPageUrl(pageA)) return true
        val path = streamA.substringBefore('?')
        return path == streamB.substringBefore('?') && STREAM_FILES.any { path.endsWith(it, ignoreCase = true) }
    }

    private val STREAM_FILES = listOf(".m3u8", ".mpd", ".mp4")

    /** "Borrar datos de navegación": el historial no guarda cookies, pero sí qué se vio. */
    @Synchronized
    fun clear() {
        save(emptyList())
    }

    internal fun resumePoint(positionMs: Long, durationMs: Long): Long? =
        positionMs.takeIf { durationMs > 0 && it >= MIN_RESUME_MS && it < durationMs - END_MARGIN_MS }

    /**
     * Guarda un cast que arrancó bien. El mismo video (misma página específica o stream) sube al
     * principio y conserva hasta dónde se había visto, salvo que [resetProgress] sea true.
     */
    @Synchronized
    fun record(
        video: VideoUrl,
        title: String,
        deviceName: String,
        now: Long = System.currentTimeMillis(),
        resetProgress: Boolean = false
    ) {
        val previous = _entries.value.firstOrNull { it.sameVideo(video.pageUrl, video.url) }
        // Las URLs resueltas de YouTube vencen: lo que vale es la página
        val entry = CastHistoryEntry(
            title = title,
            pageUrl = video.pageUrl,
            streamUrl = video.url,
            type = video.type,
            headers = video.headers.filterKeys { it.lowercase() in KEPT_HEADERS },
            deviceName = deviceName,
            castAtMs = now,
            positionMs = if (resetProgress) 0L else (previous?.positionMs ?: 0L),
            durationMs = if (resetProgress) 0L else (previous?.durationMs ?: 0L),
            nextPage = video.nextPage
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
        writeVersion++
        val trimmed = entries.take(MAX_ENTRIES)
        _entries.value = trimmed
        val target = file ?: return
        val payload = encode(trimmed)
        ioExecutor.execute { writeAtomically(target, payload) }
    }

    /** Todo el historial, para la copia de seguridad. Bloqueante: espera a que termine de cargar. */
    internal fun export(): String {
        ioExecutor.submit {}.get()
        return synchronized(this) { encode(_entries.value) }
    }

    /** Suma lo de una copia; de un video que ya estaba queda lo más reciente. Devuelve cuántos se agregaron. */
    internal fun merge(text: String): Int {
        ioExecutor.submit {}.get()
        return synchronized(this) {
            val current = _entries.value
            // La copia puede venir de otra persona: nada que no sea una dirección web llega al navegador
            val incoming = decode(text).filter { BackupContent.isWeb(it.streamUrl) }.map { e ->
                e.copy(pageUrl = e.pageUrl?.takeIf(BackupContent::isWeb), nextPage = e.nextPage?.takeIf(BackupContent::isWeb))
            }
            val merged = ArrayList<CastHistoryEntry>()
            for (entry in (current + incoming).sortedByDescending { it.castAtMs }) {
                if (merged.none { it.sameVideo(entry.pageUrl, entry.streamUrl) }) merged += entry
            }
            save(merged)
            _entries.value.count { it !in current }
        }
    }

    internal fun flushForTest() {
        ioExecutor.submit {}.get()
    }

    internal fun writeAtomically(target: File, payload: String) =
        HistoryTsv.writeAtomically(target, payload)

    // Sin "cookie": quedaban en texto plano en el archivo. Al retomar, UpstreamClient las toma del
    // CookieManager del WebView, así que no hacen falta.
    private val KEPT_HEADERS get() = HistoryTsv.KEPT_HEADERS

    internal fun encode(entries: List<CastHistoryEntry>): String = entries.joinToString("\n") { e ->
        listOf(
            e.castAtMs.toString(), e.title, e.pageUrl.orEmpty(), e.streamUrl, e.type.name, e.deviceName,
            HistoryTsv.encodeHeaders(e.headers),
            e.positionMs.toString(), e.durationMs.toString(), e.nextPage.orEmpty()
        ).joinToString("\t") { HistoryTsv.escape(it) }
    }

    internal fun decode(text: String): List<CastHistoryEntry> = text.lines().filter { it.isNotBlank() }.mapNotNull { line ->
        val f = line.split('\t').map { HistoryTsv.unescape(it) }
        if (f.size < 7) return@mapNotNull null
        CastHistoryEntry(
            title = f[1],
            pageUrl = f[2].ifEmpty { null },
            streamUrl = f[3],
            type = StreamType.entries.firstOrNull { it.name == f[4] } ?: StreamType.UNKNOWN,
            headers = HistoryTsv.decodeHeaders(f[6]),
            deviceName = f[5],
            castAtMs = f[0].toLongOrNull() ?: 0L,
            // Las líneas de antes de guardar el progreso tienen 7 campos
            positionMs = f.getOrNull(7)?.toLongOrNull() ?: 0L,
            durationMs = f.getOrNull(8)?.toLongOrNull() ?: 0L,
            nextPage = f.getOrNull(9)?.ifEmpty { null }
        )
    }
}

/** Utilidades compartidas de serialización TSV y escritura atómica para historial y cola. */
internal object HistoryTsv {

    private const val TAG = "HistoryTsv"
    val KEPT_HEADERS = setOf("referer", "origin", "user-agent")

    fun encodeHeaders(headers: Map<String, String>): String =
        headers.filterKeys { it.lowercase() in KEPT_HEADERS }
            .entries.joinToString("\u0001") { "${it.key}\u0002${it.value}" }

    fun decodeHeaders(raw: String): Map<String, String> =
        raw.split('\u0001').filter { '\u0002' in it }
            .associate { it.substringBefore('\u0002') to it.substringAfter('\u0002') }
            .filterKeys { it.lowercase() in KEPT_HEADERS }

    fun escape(s: String): String =
        s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r")

    fun unescape(s: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                out.append(when (s[i + 1]) { 't' -> '\t'; 'n' -> '\n'; 'r' -> '\r'; else -> s[i + 1] })
                i += 2
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    fun writeAtomically(target: File, payload: String) {
        val dir = target.parentFile
        var tmp: File? = null
        try {
            dir?.mkdirs()
            tmp = File.createTempFile("${target.name}.", ".tmp", dir)
            tmp.writeText(payload)
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Exception) {
            tmp?.delete()
            Log.w(TAG, "No se pudo guardar ${target.name}: ${e.message}")
        }
    }
}
