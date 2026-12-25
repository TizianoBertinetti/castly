package com.personal.castly.data.favicons

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.graphics.scale
import com.personal.castly.core.stream.UpstreamClient
import com.personal.castly.data.settings.AppSettings
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Caché local de favicons (mini-logos) por dominio para mostrar los sitios guardados en Inicio.
 * Nunca se incluye en el backup de Android y los favicons fallidos no se reintentan en la misma sesión.
 */
object FaviconStore {

    private const val DIR_NAME = "favicons"
    internal const val MAX_DISK_FILES = 200
    private const val TOUCH_INTERVAL_MS = 60L * 60L * 1000L
    private const val MAX_ICON_PX = 96
    private const val MIN_ICON_PX = 16
    private const val MAX_MEMORY_ENTRIES = 64
    private const val MAX_ICON_BYTES = 256 * 1024
    private const val MAX_HTML_BYTES = 64 * 1024
    private const val FETCH_TIMEOUT_MS = 4_000L

    private val lock = Any()
    private val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, "favicon-io").apply { isDaemon = true } }
    private val memoryCache = object : LinkedHashMap<String, Bitmap>(MAX_MEMORY_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean =
            size > MAX_MEMORY_ENTRIES
    }
    private val failedHosts = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val inFlightKeys = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val fetchLimiter = Semaphore(3)

    private var dir: File? = null

    /** Claves de los sitios cuyo ícono acaba de cambiar. */
    private val changes = MutableSharedFlow<String>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    fun init(context: Context) {
        val target = File(context.applicationContext.filesDir, DIR_NAME)
        if (!target.exists()) target.mkdirs()
        synchronized(lock) {
            dir = target
        }
    }

    /** Vacía solo la caché en RAM; los íconos guardados en disco permanecen intactos. */
    fun clearMemoryCache() {
        synchronized(lock) { memoryCache.clear() }
    }

    /** El ícono si ya está en RAM: no toca el disco, se puede pedir desde la pantalla. */
    fun peek(url: String?): Bitmap? {
        val key = hostKey(url) ?: return null
        return synchronized(lock) { memoryCache[key] }
    }

    /** El ícono de un sitio, ahora y cada vez que cambie. Avisa solo a quien muestra ese sitio y lee fuera de la pantalla. */
    fun iconOf(url: String?): Flow<Bitmap?> {
        val key = hostKey(url) ?: return flowOf(null)
        return changes.onSubscription { emit(key) }
            .filter { it == key }
            .map { cachedByKey(key) }
            .flowOn(Dispatchers.IO)
    }

    /** Devuelve el favicon ya guardado en RAM o disco para el dominio de [url]; null si todavía no existe. */
    fun getCached(url: String?): Bitmap? = hostKey(url)?.let(::cachedByKey)

    private fun cachedByKey(key: String): Bitmap? {
        synchronized(lock) {
            memoryCache[key]?.let { return it }
        }
        val folder = synchronized(lock) { dir } ?: return null
        val file = File(folder, "$key.png")
        if (!file.isFile) return null
        val decoded = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull() ?: return null
        val now = System.currentTimeMillis()
        if (now - file.lastModified() > TOUCH_INTERVAL_MS) {
            ioExecutor.execute { runCatching { file.setLastModified(now) } }
        }
        synchronized(lock) {
            memoryCache[key] = decoded
        }
        return decoded
    }

    /** Guarda en caché y disco un favicon entregado por el WebView u obtenido por red. */
    fun save(pageUrl: String?, icon: Bitmap?) {
        if (icon == null || icon.width < MIN_ICON_PX || icon.height < MIN_ICON_PX) return
        val key = hostKey(pageUrl) ?: return
        val normalized = normalizeBitmap(icon)
        synchronized(lock) {
            val current = memoryCache[key]
            if (current != null && current.width >= normalized.width && current.height >= normalized.height) {
                return
            }
            memoryCache[key] = normalized
        }
        failedHosts.remove(key)
        changes.tryEmit(key)

        val folder = synchronized(lock) { dir } ?: return
        ioExecutor.execute {
            runCatching {
                if (!folder.exists()) folder.mkdirs()
                val tmp = File(folder, "$key.png.tmp")
                val dst = File(folder, "$key.png")
                FileOutputStream(tmp).use { out ->
                    normalized.compress(Bitmap.CompressFormat.PNG, 95, out)
                }
                if (dst.exists()) dst.delete()
                if (tmp.renameTo(dst)) {
                    pruneDiskCache(folder)
                } else {
                    tmp.delete()
                }
            }
        }
    }

    /** Conserva como máximo [maxFiles] íconos PNG más recientes y limpia temporales huérfanos. */
    internal fun pruneDiskCache(folder: File, maxFiles: Int = MAX_DISK_FILES): Int {
        if (!folder.isDirectory || maxFiles < 0) return 0
        val entries = folder.listFiles()?.filter { it.isFile }.orEmpty()
        val pngs = ArrayList<File>(entries.size)
        for (entry in entries) {
            when {
                entry.name.endsWith(".png.tmp") -> runCatching { entry.delete() }
                entry.name.endsWith(".png") -> pngs += entry
            }
        }
        if (pngs.size <= maxFiles) return 0
        pngs.sortWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
        val excess = pngs.size - maxFiles
        var deleted = 0
        for (i in 0 until excess) {
            if (runCatching { pngs[i].delete() }.getOrDefault(false)) {
                deleted++
            }
        }
        return deleted
    }

    /**
     * Si no está en caché local ni falló antes en esta sesión, intenta descargar el favicon del sitio
     * (`/favicon.ico` o `<link rel="icon">` del HTML raíz) en [Dispatchers.IO].
     */
    suspend fun fetchIfMissing(url: String?): Bitmap? {
        val key = hostKey(url) ?: return null
        synchronized(lock) { memoryCache[key] }?.let { return it }
        // El disco se lee afuera del hilo de la ventana: al abrir se piden todos los sitios juntos
        withContext(Dispatchers.IO) { getCached(url) }?.let { return it }
        if (key in failedHosts) return null
        val baseUrl = canonicalBaseUrl(url) ?: return null
        if (!inFlightKeys.add(key)) return synchronized(lock) { memoryCache[key] }

        return try {
            fetchLimiter.withPermit {
                withContext(Dispatchers.IO) {
                    getCached(url)?.let { return@withContext it }
                    val client = UpstreamClient()
                    val direct = downloadBitmap(client, "$baseUrl/favicon.ico")
                    if (direct != null) {
                        save(baseUrl, direct)
                        return@withContext getCached(baseUrl) ?: direct
                    }
                    val html = downloadHtmlSnippet(client, baseUrl)
                    val iconUrl = html?.let { extractIconUrlFromHtml(it, baseUrl) }
                    val parsed = iconUrl?.let { downloadBitmap(client, it) }
                    if (parsed != null) {
                        save(baseUrl, parsed)
                        getCached(baseUrl) ?: parsed
                    } else {
                        failedHosts += key
                        null
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e // se fue de la pantalla: no es que el sitio no tenga ícono
        } catch (_: Exception) {
            failedHosts += key
            null
        } finally {
            inFlightKeys.remove(key)
        }
    }

    private fun downloadBitmap(client: UpstreamClient, url: String): Bitmap? {
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return null
        }
        return runCatching {
            client.execute(url, FAVICON_HEADERS, timeoutMs = FETCH_TIMEOUT_MS).use { resp ->
                if (!resp.isSuccessful) return null
                val contentType = resp.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
                if ("svg" in contentType || "html" in contentType) return null
                val bytes = readLimited(resp.body?.byteStream(), resp.body?.contentLength() ?: -1L, MAX_ICON_BYTES)
                    ?: return null
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
                if (bmp.width < MIN_ICON_PX || bmp.height < MIN_ICON_PX) null else bmp
            }
        }.getOrNull()
    }

    private fun downloadHtmlSnippet(client: UpstreamClient, url: String): String? = runCatching {
        client.execute(url, HTML_HEADERS, timeoutMs = FETCH_TIMEOUT_MS).use { resp ->
            if (!resp.isSuccessful) return null
            val bytes = readLimited(resp.body?.byteStream(), -1L, MAX_HTML_BYTES) ?: return null
            String(bytes, Charsets.UTF_8)
        }
    }.getOrNull()

    private fun readLimited(input: java.io.InputStream?, declaredLen: Long, maxBytes: Int): ByteArray? {
        if (input == null) return null
        if (declaredLen > maxBytes) return null
        return input.use { stream ->
            val out = java.io.ByteArrayOutputStream(if (declaredLen in 1..maxBytes) declaredLen.toInt() else 8192)
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) break
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }

    private fun normalizeBitmap(icon: Bitmap): Bitmap {
        if (icon.width <= MAX_ICON_PX && icon.height <= MAX_ICON_PX) return icon
        val ratio = minOf(MAX_ICON_PX.toFloat() / icon.width, MAX_ICON_PX.toFloat() / icon.height)
        val w = (icon.width * ratio).toInt().coerceAtLeast(MIN_ICON_PX)
        val h = (icon.height * ratio).toInt().coerceAtLeast(MIN_ICON_PX)
        return icon.scale(w, h)
    }

    private fun canonicalBaseUrl(rawUrl: String?): String? {
        val host = AppSettings.normalizeSiteHost(rawUrl) ?: return null
        val scheme = runCatching { URI(rawUrl?.trim().orEmpty()).scheme?.lowercase(Locale.ROOT) }
            .getOrNull()
            ?.takeIf { it == "http" || it == "https" }
            ?: "https"
        val origHost = runCatching { URI(rawUrl?.trim().orEmpty()).host?.takeIf { it.isNotBlank() } }.getOrNull()
            ?: host
        return "$scheme://$origHost"
    }

    /** Clave determinista (SHA-256 corta) del dominio normalizado; null si no hay host válido. */
    internal fun hostKey(url: String?): String? {
        val host = AppSettings.normalizeSiteHost(url) ?: return null
        val digest = MessageDigest.getInstance("SHA-256").digest(host.toByteArray(Charsets.UTF_8))
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    /**
     * Extrae la mejor URL de icono (`apple-touch-icon`, `icon`, `shortcut icon`) de un HTML y la
     * resuelve contra [baseUrl]. Descarta SVGs y esquemas que no sean `http`/`https`.
     */
    internal fun extractIconUrlFromHtml(html: String, baseUrl: String): String? {
        val base = runCatching { URI(baseUrl) }.getOrNull() ?: return null
        val candidates = ArrayList<Pair<Int, String>>()
        for (match in LINK_TAG_REGEX.findAll(html)) {
            val tag = match.value
            val rel = attrValue(tag, REL_ATTR_REGEX)?.lowercase(Locale.ROOT) ?: continue
            val href = attrValue(tag, HREF_ATTR_REGEX)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val priority = when {
                "apple-touch-icon" in rel -> 3
                rel == "icon" || " icon" in rel || "icon " in rel -> 2
                "shortcut icon" in rel -> 1
                else -> 0
            }
            if (priority == 0) continue
            val resolved = runCatching { base.resolve(href).toString() }.getOrNull() ?: continue
            if (!resolved.startsWith("http://", ignoreCase = true) && !resolved.startsWith("https://", ignoreCase = true)) {
                continue
            }
            if (resolved.substringBefore('?').substringBefore('#').endsWith(".svg", ignoreCase = true)) {
                continue
            }
            candidates += priority to resolved
        }
        return candidates.maxByOrNull { it.first }?.second
    }

    private fun attrValue(tag: String, regex: Regex): String? {
        val match = regex.find(tag) ?: return null
        return match.groupValues.drop(1).firstOrNull { it.isNotEmpty() }
    }

    private val FAVICON_HEADERS = mapOf(
        "Accept" to "image/png,image/webp,image/x-icon,image/*;q=0.8,*/*;q=0.5"
    )
    private val HTML_HEADERS = mapOf(
        "Accept" to "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8"
    )

    private val LINK_TAG_REGEX = Regex("<link\\b[^>]*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val REL_ATTR_REGEX = Regex("\\brel\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'>]+))", RegexOption.IGNORE_CASE)
    private val HREF_ATTR_REGEX = Regex("\\bhref\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'>]+))", RegexOption.IGNORE_CASE)
}
