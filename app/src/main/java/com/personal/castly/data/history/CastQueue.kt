package com.personal.castly.data.history

import android.content.Context
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.SubtitleTrack
import com.personal.castly.core.sniffer.VideoUrl
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.Executors

/**
 * Cola de videos para reproducir en cadena. Persiste de forma atómica en el dispositivo (sin
 * guardar cookies) para sobrevivir a cierres de la app, admite reordenamiento y salto directo.
 */
object CastQueue {

    const val MAX_ITEMS = 30
    const val DUPLICATE = -1
    const val FULL = -2
    private const val FILE = "cola_de_reproduccion.txt"

    private val lock = Any()
    private val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, "cast-queue-io").apply { isDaemon = true } }
    private var file: File? = null
    private var writeVersion = 0L

    private val _items = MutableStateFlow<List<VideoUrl>>(emptyList())
    val items: StateFlow<List<VideoUrl>> = _items.asStateFlow()

    fun init(context: Context) = initWithFile(File(context.filesDir, FILE), syncLoad = false)

    internal fun initForTest(target: File?) = initWithFile(target, syncLoad = true)

    private fun initWithFile(target: File?, syncLoad: Boolean) {
        val safeTarget = synchronized(lock) {
            file = target
            writeVersion = 0L
            target
        } ?: return
        val load = {
            val text = runCatching { safeTarget.takeIf { it.exists() }?.readText().orEmpty() }.getOrDefault("")
            val decoded = decode(text).take(MAX_ITEMS)
            synchronized(lock) {
                if (file === safeTarget && writeVersion == 0L) {
                    _items.value = decoded
                }
            }
        }
        if (syncLoad) load() else ioExecutor.execute(load)
    }

    /** true si el video o página ya está en la cola. */
    fun contains(video: VideoUrl): Boolean = synchronized(lock) {
        _items.value.any { matches(video, it) }
    }

    data class BatchAddResult(
        val added: Int,
        val duplicates: Int,
        val skippedFull: Int,
        val queueSize: Int
    )

    /** @return cuántos quedan en la cola, [DUPLICATE] si ya estaba o [FULL] si alcanzó [MAX_ITEMS]. */
    fun add(video: VideoUrl): Int = synchronized(lock) {
        val current = _items.value
        val repeated = current.any { matches(video, it) }
        when {
            repeated -> DUPLICATE
            current.size >= MAX_ITEMS -> FULL
            else -> {
                val sanitized = video.copy(
                    headers = video.headers.filterKeys { it.lowercase() in HistoryTsv.KEPT_HEADERS }
                )
                val updated = current + sanitized
                saveLocked(updated)
                updated.size
            }
        }
    }

    /** Agrega varios videos en orden con una sola escritura a disco, omitiendo duplicados y respetando [MAX_ITEMS]. */
    fun addAll(videos: List<VideoUrl>): BatchAddResult = synchronized(lock) {
        if (videos.isEmpty()) {
            return BatchAddResult(added = 0, duplicates = 0, skippedFull = 0, queueSize = _items.value.size)
        }
        val mutable = _items.value.toMutableList()
        var added = 0
        var duplicates = 0
        var skippedFull = 0
        for (video in videos) {
            when {
                mutable.any { matches(video, it) } -> duplicates++
                mutable.size >= MAX_ITEMS -> skippedFull++
                else -> {
                    mutable += video.copy(
                        headers = video.headers.filterKeys { it.lowercase() in HistoryTsv.KEPT_HEADERS }
                    )
                    added++
                }
            }
        }
        if (added > 0) saveLocked(mutable)
        BatchAddResult(
            added = added,
            duplicates = duplicates,
            skippedFull = skippedFull,
            queueSize = mutable.size
        )
    }

    /** Mueve el ítem en [fromIndex] a [toIndex] dentro de la cola. */
    fun move(fromIndex: Int, toIndex: Int): Boolean = synchronized(lock) {
        val current = _items.value
        if (fromIndex !in current.indices || toIndex !in current.indices || fromIndex == toIndex) return false
        val mutable = current.toMutableList()
        val moved = mutable.removeAt(fromIndex)
        mutable.add(toIndex, moved)
        saveLocked(mutable)
        true
    }

    /** Mueve el ítem en [index] al primer lugar de la cola. */
    fun moveToTop(index: Int): Boolean = move(index, 0)

    /** Inserta [video] al principio de la cola (p. ej. al volver al stream anterior), sin duplicar. */
    fun prepend(video: VideoUrl) = synchronized(lock) {
        val sanitized = video.copy(
            headers = video.headers.filterKeys { it.lowercase() in HistoryTsv.KEPT_HEADERS }
        )
        val deduplicated = _items.value.filterNot { matches(video, it) }
        saveLocked(listOf(sanitized) + deduplicated)
    }

    private fun matches(candidate: VideoUrl, existing: VideoUrl): Boolean =
        CastHistory.sameVideo(candidate.pageUrl, candidate.url, existing.pageUrl, existing.url)

    /** Saca y devuelve el ítem coincidente de la cola; null si ya no estaba. */
    fun take(video: VideoUrl): VideoUrl? = synchronized(lock) {
        val current = _items.value
        val idx = current.indexOfFirst { it.url == video.url && it.pageUrl == video.pageUrl }
        if (idx < 0) return null
        val picked = current[idx]
        saveLocked(current.filterIndexed { i, _ -> i != idx })
        picked
    }

    /** Por el video y no por la posición: si la cola cambió mientras tanto, no se saca otro (C-8). */
    fun remove(video: VideoUrl) = synchronized(lock) {
        val updated = _items.value.filterNot { it.url == video.url && it.pageUrl == video.pageUrl }
        if (updated.size != _items.value.size) saveLocked(updated)
    }

    fun clear() = synchronized(lock) {
        if (_items.value.isNotEmpty() || file?.exists() == true) {
            saveLocked(emptyList())
        }
    }

    /** El próximo, sacándolo de la cola; null si no hay. */
    fun next(): VideoUrl? = synchronized(lock) {
        val current = _items.value
        val first = current.firstOrNull() ?: return null
        saveLocked(current.drop(1))
        first
    }

    private fun saveLocked(list: List<VideoUrl>) {
        writeVersion++
        val trimmed = list.take(MAX_ITEMS)
        _items.value = trimmed
        val target = file ?: return
        val payload = encode(trimmed)
        ioExecutor.execute { HistoryTsv.writeAtomically(target, payload) }
    }

    internal fun flushForTest() {
        ioExecutor.submit {}.get()
    }

    internal fun encode(list: List<VideoUrl>): String = list.joinToString("\n") { v ->
        val subsEncoded = v.subtitles
            .filter { it.url.startsWith("http", ignoreCase = true) }
            .joinToString("\u0003") { "${it.url}\u0004${it.language.orEmpty()}\u0004${it.label.orEmpty()}" }
        listOf(
            v.url,
            v.type.name,
            v.title.orEmpty(),
            v.pageUrl.orEmpty(),
            v.sourceFrame.orEmpty(),
            HistoryTsv.encodeHeaders(v.headers),
            subsEncoded,
            v.nextPage.orEmpty()
        ).joinToString("\t") { HistoryTsv.escape(it) }
    }

    internal fun decode(text: String): List<VideoUrl> = text.lines().filter { it.isNotBlank() }.mapNotNull { line ->
        val f = line.split('\t').map { HistoryTsv.unescape(it) }
        if (f.size < 6 || f[0].isBlank()) return@mapNotNull null
        val subs = f.getOrNull(6).orEmpty()
            .split('\u0003')
            .filter { it.isNotBlank() }
            .mapNotNull { raw ->
                val parts = raw.split('\u0004')
                val u = parts.getOrNull(0)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                SubtitleTrack(u, parts.getOrNull(1)?.ifEmpty { null }, parts.getOrNull(2)?.ifEmpty { null })
            }
        VideoUrl(
            url = f[0],
            type = StreamType.entries.firstOrNull { it.name == f[1] } ?: StreamType.UNKNOWN,
            title = f[2].ifEmpty { null },
            pageUrl = f[3].ifEmpty { null },
            sourceFrame = f[4].ifEmpty { null },
            headers = HistoryTsv.decodeHeaders(f[5]),
            subtitles = subs,
            nextPage = f.getOrNull(7)?.ifEmpty { null }
        )
    }
}
