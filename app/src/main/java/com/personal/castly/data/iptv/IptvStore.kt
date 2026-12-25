package com.personal.castly.data.iptv

import com.personal.castly.core.sniffer.BrowserIdentity
import android.content.Context
import com.personal.castly.core.stream.IptvChannel
import com.personal.castly.core.stream.M3uPlaylist
import com.personal.castly.core.stream.Subtitles
import com.personal.castly.core.stream.UpstreamClient
import com.personal.castly.data.history.HistoryTsv
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.UUID
import java.util.concurrent.Executors

/** Lista IPTV importada y guardada localmente. */
data class IptvPlaylist(
    val id: String,
    val name: String,
    val sourceUrl: String?,
    val updatedAtMs: Long,
    val channels: List<IptvChannel>,
    /** De dónde se bajó de verdad, tras las redirecciones: los canales con ruta relativa salen de acá. */
    val baseUrl: String? = null
)

/** Almacenamiento atómico en disco de listas IPTV (`.m3u`) y canales favoritos. */
object IptvStore {

    const val MAX_PLAYLISTS = 10
    const val MAX_FAVORITES = 500
    const val MAX_M3U_BYTES = 8 * 1024 * 1024

    private const val DIR_NAME = "iptv"
    private const val INDEX_FILE = "listas.tsv"
    private const val FAVORITES_FILE = "favoritos.txt"
    private const val FETCH_TIMEOUT_MS = 20_000L
    private val SAFE_ID = Regex("""^[A-Za-z0-9_-]{1,64}$""")

    sealed class ImportResult {
        data class Success(val playlist: IptvPlaylist, val truncated: Boolean) : ImportResult()
        data class Error(val message: String) : ImportResult()
    }

    private val lock = Any()
    private val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, "iptv-store-io").apply { isDaemon = true } }
    private var rootDir: File? = null
    private var initEpoch = 0L
    private var writeVersion = 0L
    private var loaded = false
    private var loadScheduled = false

    private val _playlists = MutableStateFlow<List<IptvPlaylist>>(emptyList())
    val playlists: StateFlow<List<IptvPlaylist>> = _playlists.asStateFlow()

    private val _favoriteUrls = MutableStateFlow<Set<String>>(emptySet())
    val favoriteUrls: StateFlow<Set<String>> = _favoriteUrls.asStateFlow()

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    /** Registra la carpeta IPTV sin parsear listas `.m3u` al arrancar; la lectura ocurre bajo demanda en [ensureLoaded]. */
    fun init(context: Context) = initWithDir(File(context.applicationContext.filesDir, DIR_NAME), eagerSync = false)

    internal fun initForTest(dir: File?, lazy: Boolean = false) = initWithDir(dir, eagerSync = !lazy)

    internal fun flushForTest() {
        ioExecutor.submit {}.get()
    }

    private fun initWithDir(dir: File?, eagerSync: Boolean) {
        val hasDir = synchronized(lock) {
            initEpoch++
            rootDir = dir
            writeVersion = 0L
            loaded = false
            loadScheduled = false
            _loading.value = false
            _playlists.value = emptyList()
            _favoriteUrls.value = emptySet()
            dir != null
        }
        if (hasDir && eagerSync) {
            ensureLoadedSync()
        }
    }

    /** Carga desde disco las listas `.m3u` y favoritos en segundo plano la primera vez que se consultan. */
    fun ensureLoaded() {
        val snapshot = synchronized(lock) {
            if (loaded || loadScheduled) return
            val dir = rootDir ?: return
            loadScheduled = true
            _loading.value = true
            Triple(dir, initEpoch, writeVersion)
        }
        val (target, expectedEpoch, expectedVersion) = snapshot
        ioExecutor.execute {
            val loadedLists = loadPlaylistsLockedOut(target)
            val loadedFavs = loadFavoritesLockedOut(target)
            synchronized(lock) {
                if (initEpoch == expectedEpoch) {
                    if (!loaded && writeVersion == expectedVersion) {
                        _playlists.value = loadedLists
                        _favoriteUrls.value = loadedFavs
                    }
                    loaded = true
                    _loading.value = false
                }
            }
        }
    }

    private fun ensureLoadedSync() {
        val snapshot = synchronized(lock) {
            if (loaded) return
            val dir = rootDir ?: return
            loadScheduled = true
            Triple(dir, initEpoch, writeVersion)
        }
        val (target, expectedEpoch, expectedVersion) = snapshot
        val loadedLists = loadPlaylistsLockedOut(target)
        val loadedFavs = loadFavoritesLockedOut(target)
        synchronized(lock) {
            if (initEpoch == expectedEpoch) {
                if (!loaded && writeVersion == expectedVersion) {
                    _playlists.value = loadedLists
                    _favoriteUrls.value = loadedFavs
                }
                loaded = true
                _loading.value = false
            }
        }
    }

    fun importFromText(
        name: String,
        rawText: String,
        sourceUrl: String? = null,
        existingId: String? = null,
        baseUrl: String? = sourceUrl
    ): ImportResult {
        if (rawText.toByteArray(Charsets.UTF_8).size > MAX_M3U_BYTES) {
            return ImportResult.Error("La lista supera el máximo permitido de 8 MB")
        }
        val parseResult = M3uPlaylist.parse(rawText, baseUrl = baseUrl ?: sourceUrl)
        val parsed = when (parseResult) {
            M3uPlaylist.ParseResult.IsSingleHlsStream -> return ImportResult.Error(
                "Ese enlace es un video suelto (.m3u8), no una lista de canales IPTV. Abrilo desde el navegador para enviarlo al TV."
            )
            M3uPlaylist.ParseResult.Empty -> return ImportResult.Error(
                "No se encontraron canales públicos HTTP/HTTPS válidos en la lista."
            )
            is M3uPlaylist.ParseResult.Success -> parseResult
        }

        val cleanUrl = sourceUrl?.trim()?.takeIf { M3uPlaylist.isPublicHttpUrl(it) }
        val safeName = name.trim().take(60).ifEmpty { deriveName(cleanUrl, "Lista IPTV") }
        val now = System.currentTimeMillis()

        ensureLoadedSync()
        synchronized(lock) {
            val current = _playlists.value
            val existing = existingId?.let { id -> current.firstOrNull { it.id == id } }
            if (existing == null && current.size >= MAX_PLAYLISTS) {
                return ImportResult.Error("Podés guardar hasta $MAX_PLAYLISTS listas IPTV. Borrá una para importar otra.")
            }
            val id = existing?.id ?: UUID.randomUUID().toString()
            val updatedList = IptvPlaylist(
                id = id,
                name = safeName,
                sourceUrl = cleanUrl ?: existing?.sourceUrl,
                updatedAtMs = now,
                channels = parsed.channels,
                baseUrl = baseUrl?.takeIf { it != cleanUrl && M3uPlaylist.isPublicHttpUrl(it) }
            )
            val newLists = if (existing != null) {
                current.map { if (it.id == id) updatedList else it }
            } else {
                listOf(updatedList) + current
            }
            savePlaylistsLocked(newLists, rawTextToCache = id to rawText)
            return ImportResult.Success(updatedList, parsed.truncated)
        }
    }

    fun importFromUrl(
        url: String,
        customName: String? = null,
        fetcher: ((String) -> Pair<String, String>)? = null
    ): ImportResult {
        val normalized = normalizeInputUrl(url)
            ?: return ImportResult.Error("Ingresá una URL http:// o https:// válida y pública.")
        val (body, finalUrl) = try {
            fetcher?.invoke(normalized) ?: downloadM3u(normalized)
        } catch (e: Exception) {
            return ImportResult.Error("No se pudo descargar la lista: ${e.message ?: "error de red"}")
        }
        val listName = customName?.trim()?.ifEmpty { null } ?: deriveName(finalUrl.ifBlank { normalized }, "Lista IPTV")
        return importFromText(
            name = listName,
            rawText = body,
            sourceUrl = normalized,
            baseUrl = finalUrl.ifBlank { normalized }
        )
    }

    fun refreshPlaylist(
        id: String,
        fetcher: ((String) -> Pair<String, String>)? = null
    ): ImportResult {
        ensureLoadedSync()
        val current = synchronized(lock) { _playlists.value.firstOrNull { it.id == id } }
            ?: return ImportResult.Error("La lista ya no existe.")
        val sourceUrl = current.sourceUrl
            ?: return ImportResult.Error("Las listas importadas desde archivo local no se actualizan por red.")
        if (!M3uPlaylist.isPublicHttpUrl(sourceUrl)) {
            return ImportResult.Error("La URL guardada ya no es válida.")
        }
        val (body, finalUrl) = try {
            fetcher?.invoke(sourceUrl) ?: downloadM3u(sourceUrl)
        } catch (e: Exception) {
            return ImportResult.Error("No se pudo actualizar la lista: ${e.message ?: "error de red"}")
        }
        return importFromText(
            name = current.name,
            rawText = body,
            sourceUrl = sourceUrl,
            existingId = id,
            baseUrl = finalUrl.ifBlank { sourceUrl }
        )
    }

    fun deletePlaylist(id: String) {
        ensureLoadedSync()
        synchronized(lock) {
            val current = _playlists.value
            val next = current.filterNot { it.id == id }
            if (next.size == current.size) return
            savePlaylistsLocked(next, deleteId = id)
        }
    }

    /** Alterna favorito por URL exacta del canal. Devuelve true si quedó guardado. */
    fun toggleFavorite(channelUrl: String): Boolean {
        val clean = channelUrl.trim()
        if (clean.isEmpty()) return false
        ensureLoadedSync()
        synchronized(lock) {
            val current = _favoriteUrls.value
            val nowFavorite: Boolean
            val next = LinkedHashSet(current)
            if (next.remove(clean)) {
                nowFavorite = false
            } else {
                while (next.size >= MAX_FAVORITES) {
                    val oldest = next.firstOrNull() ?: break
                    next.remove(oldest)
                }
                next.add(clean)
                nowFavorite = true
            }
            saveFavoritesLocked(next)
            return nowFavorite
        }
    }

    /** Una lista tal como se importó, para la copia de seguridad. */
    data class Saved(val name: String, val sourceUrl: String?, val text: String)

    internal fun export(): List<Saved> {
        ensureLoadedSync()
        ioExecutor.submit {}.get()
        val (dir, lists) = synchronized(lock) { rootDir to _playlists.value }
        if (dir == null) return emptyList()
        return lists.mapNotNull { list ->
            runCatching { File(dir, "${list.id}.m3u").readText() }.getOrNull()?.let { Saved(list.name, list.sourceUrl, it) }
        }
    }

    internal fun exportFavorites(): List<String> {
        ensureLoadedSync()
        return synchronized(lock) { _favoriteUrls.value.toList() }
    }

    /** Agrega las listas que falten; devuelve cuántas entraron. */
    internal fun merge(lists: List<Saved>): Int {
        ensureLoadedSync()
        // Cada importación queda primera: al revés conservan el orden
        return lists.asReversed().count { saved ->
            val known = if (saved.sourceUrl != null) {
                _playlists.value.any { it.sourceUrl == saved.sourceUrl }
            } else {
                // Dos listas distintas pueden llamarse igual ("playlist.m3u")
                val urls = (M3uPlaylist.parse(saved.text) as? M3uPlaylist.ParseResult.Success)?.channels?.map { it.url }
                _playlists.value.any { it.name == saved.name && it.channels.map { c -> c.url } == urls }
            }
            !known && importFromText(saved.name, saved.text, saved.sourceUrl) is ImportResult.Success
        }
    }

    internal fun mergeFavorites(urls: List<String>): Int {
        ensureLoadedSync()
        synchronized(lock) {
            val current = _favoriteUrls.value
            val added = urls.filter { it !in current && M3uPlaylist.isPublicHttpUrl(it) }.distinct().take(MAX_FAVORITES - current.size)
            if (added.isNotEmpty()) saveFavoritesLocked(current + added)
            return added.size
        }
    }

    private fun downloadM3u(url: String): Pair<String, String> {
        val client = UpstreamClient()
        val headers = mapOf("User-Agent" to DEFAULT_FETCH_UA)
        client.execute(url, headers, timeoutMs = FETCH_TIMEOUT_MS).use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            val body = resp.body ?: return "" to resp.request.url.toString()
            val declared = body.contentLength()
            if (declared > MAX_M3U_BYTES) throw IOException("archivo demasiado grande")
            val out = ByteArrayOutputStream(if (declared in 1..MAX_M3U_BYTES) declared.toInt() else 64 * 1024)
            body.byteStream().use { input ->
                val buf = ByteArray(32 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    total += read
                    if (total > MAX_M3U_BYTES) throw IOException("archivo supera el tope de 8 MB")
                    out.write(buf, 0, read)
                }
            }
            return Subtitles.decodeBytes(out.toByteArray()) to resp.request.url.toString()
        }
    }

    private fun savePlaylistsLocked(
        list: List<IptvPlaylist>,
        rawTextToCache: Pair<String, String>? = null,
        deleteId: String? = null
    ) {
        writeVersion++
        val trimmed = list.take(MAX_PLAYLISTS)
        _playlists.value = trimmed
        val dir = rootDir ?: return
        val indexPayload = encodeIndex(trimmed)
        ioExecutor.execute {
            if (rawTextToCache != null && SAFE_ID.matches(rawTextToCache.first)) {
                HistoryTsv.writeAtomically(File(dir, "${rawTextToCache.first}.m3u"), rawTextToCache.second)
            }
            if (deleteId != null && SAFE_ID.matches(deleteId)) {
                File(dir, "$deleteId.m3u").delete()
            }
            HistoryTsv.writeAtomically(File(dir, INDEX_FILE), indexPayload)
        }
    }

    private fun saveFavoritesLocked(favs: Set<String>) {
        writeVersion++
        val immutable = favs.toSet()
        _favoriteUrls.value = immutable
        val dir = rootDir ?: return
        val payload = immutable.joinToString("\n") { HistoryTsv.escape(it) }
        ioExecutor.execute {
            HistoryTsv.writeAtomically(File(dir, FAVORITES_FILE), payload)
        }
    }

    private fun loadPlaylistsLockedOut(dir: File): List<IptvPlaylist> {
        val indexFile = File(dir, INDEX_FILE)
        val rawIndex = runCatching { indexFile.takeIf { it.isFile }?.readText().orEmpty() }.getOrDefault("")
        if (rawIndex.isBlank()) return emptyList()
        return rawIndex.lines().filter { it.isNotBlank() }.mapNotNull { line ->
            val fields = line.split('\t').map { HistoryTsv.unescape(it) }
            if (fields.size < 4) return@mapNotNull null
            val id = fields[0].takeIf { SAFE_ID.matches(it) } ?: return@mapNotNull null
            val name = fields[1].ifBlank { "Lista IPTV" }
            val sourceUrl = fields[2].ifBlank { null }?.takeIf { M3uPlaylist.isPublicHttpUrl(it) }
            val updatedAt = fields[3].toLongOrNull() ?: 0L
            val baseUrl = fields.getOrNull(4)?.takeIf { M3uPlaylist.isPublicHttpUrl(it) }
            val m3uFile = File(dir, "$id.m3u")
            val rawM3u = runCatching { m3uFile.takeIf { it.isFile }?.readText().orEmpty() }.getOrDefault("")
            val channels = (M3uPlaylist.parse(rawM3u, baseUrl = baseUrl ?: sourceUrl) as? M3uPlaylist.ParseResult.Success)
                ?.channels
                .orEmpty()
            IptvPlaylist(id = id, name = name, sourceUrl = sourceUrl, updatedAtMs = updatedAt, channels = channels, baseUrl = baseUrl)
        }.take(MAX_PLAYLISTS)
    }

    private fun loadFavoritesLockedOut(dir: File): Set<String> {
        val favFile = File(dir, FAVORITES_FILE)
        val text = runCatching { favFile.takeIf { it.isFile }?.readText().orEmpty() }.getOrDefault("")
        if (text.isBlank()) return emptySet()
        return text.lines()
            .map { HistoryTsv.unescape(it).trim() }
            .filter { it.isNotEmpty() && M3uPlaylist.isPublicHttpUrl(it) }
            .take(MAX_FAVORITES)
            .toCollection(LinkedHashSet())
    }

    private fun encodeIndex(list: List<IptvPlaylist>): String = list.joinToString("\n") { p ->
        listOf(
            p.id,
            p.name,
            p.sourceUrl.orEmpty(),
            p.updatedAtMs.toString(),
            p.baseUrl.orEmpty()
        ).joinToString("\t") { HistoryTsv.escape(it) }
    }

    internal fun normalizeInputUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null
        val candidate = if ("://" in trimmed) trimmed else "https://$trimmed"
        return candidate.takeIf { M3uPlaylist.isPublicHttpUrl(it) }
    }

    internal fun deriveName(url: String?, fallback: String): String {
        if (url.isNullOrBlank()) return fallback
        val uri = runCatching { URI(url) }.getOrNull() ?: return fallback
        val segment = uri.rawPath.orEmpty().substringAfterLast('/')
            .substringBeforeLast('.')
            .trim()
            .takeIf { it.isNotEmpty() && it.length <= 40 }
        return segment ?: uri.host?.removePrefix("www.")?.takeIf { it.isNotBlank() } ?: fallback
    }

    private const val DEFAULT_FETCH_UA = BrowserIdentity.MOBILE
}
