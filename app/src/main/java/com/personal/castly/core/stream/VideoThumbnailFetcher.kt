package com.personal.castly.core.stream

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.webkit.CookieManager
import androidx.core.graphics.scale
import androidx.core.net.toUri
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Metadatos ligeros para mostrar miniaturas 16:9 y duración en las hojas de selección sin
 * levantar un reproductor completo por cada fila.
 */
data class VideoPreviewMeta(
    val thumbnail: Bitmap? = null,
    val durationMs: Long? = null,
    val isLive: Boolean = false
)

object VideoThumbnailFetcher {

    private const val MAX_CACHE_ENTRIES = 24
    private const val LOAD_TIMEOUT_MS = 3_500L
    private const val SEGMENT_TIMEOUT_MS = 2_500L
    private const val MAX_PREVIEW_BYTES = 2_500_000L
    private const val THUMB_WIDTH = 320
    private const val THUMB_HEIGHT = 180
    private const val TMP_DIR_NAME = "thumbs_tmp"

    private val semaphore = Semaphore(2)
    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, VideoPreviewMeta>(MAX_CACHE_ENTRIES, 0.75f, true) {
        // Compose puede seguir dibujando un ImageBitmap evictado en memoria; lo libera el GC.
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, VideoPreviewMeta>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    /** Lectura inmediata de caché para evitar parpadeos al reabrir una hoja. */
    fun peek(url: String): VideoPreviewMeta? = synchronized(cacheLock) { cache[url] }

    /** Vacía la caché en RAM ante avisos de poca memoria o cuando la interfaz pasa a segundo plano. */
    fun clearMemoryCache() {
        synchronized(cacheLock) { cache.clear() }
    }

    /** Borra archivos temporales huérfanos dejados en `cacheDir/thumbs_tmp` por un cierre abrupto previo. */
    fun cleanupOrphanTempFiles(context: Context): Int =
        cleanupOrphanTempDir(File(context.applicationContext.cacheDir, TMP_DIR_NAME))

    internal fun cleanupOrphanTempDir(tmpDir: File): Int {
        if (!tmpDir.isDirectory) return 0
        var deleted = 0
        tmpDir.listFiles().orEmpty().forEach { entry ->
            if (entry.isFile && runCatching { entry.delete() }.getOrDefault(false)) {
                deleted++
            }
        }
        return deleted
    }

    private fun putCached(url: String, meta: VideoPreviewMeta) {
        synchronized(cacheLock) {
            cache[url] = meta
        }
    }

    /** Carga la miniatura y duración de [video] respetando el tope de concurrencia y tiempo. */
    suspend fun load(
        context: Context,
        video: VideoUrl,
        headers: Map<String, String>
    ): VideoPreviewMeta {
        peek(video.url)?.let { return it }

        when (video.type) {
            StreamType.WEBSOCKET -> {
                return VideoPreviewMeta(isLive = true).also { putCached(video.url, it) }
            }
            StreamType.DASH -> {
                // Los manifiestos MPD los reproduce el preview inline con Media3; MediaMetadataRetriever no los abre.
                return VideoPreviewMeta().also { putCached(video.url, it) }
            }
            else -> Unit
        }

        val appCtx = context.applicationContext
        return semaphore.withPermit {
            peek(video.url)?.let { return@withPermit it }
            val loaded = withTimeoutOrNull(LOAD_TIMEOUT_MS) {
                withContext(Dispatchers.IO) {
                    try {
                        when {
                            isLocalUri(video.url) -> extractLocal(appCtx, video.url)
                            video.type == StreamType.HLS ||
                                video.url.substringBefore('?').endsWith(".m3u8", ignoreCase = true) ->
                                extractHls(appCtx, video, headers)
                            else -> extractRemoteMedia(video, headers)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
            }
            if (loaded != null) {
                putCached(video.url, loaded)
                loaded
            } else {
                VideoPreviewMeta()
            }
        }
    }

    private fun isLocalUri(url: String): Boolean =
        url.startsWith("content://", ignoreCase = true) || url.startsWith("file://", ignoreCase = true)

    private fun extractLocal(context: Context, uriString: String): VideoPreviewMeta {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uriString.toUri())
            extractFromRetriever(retriever, useIntrinsicDuration = true)
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun extractRemoteMedia(video: VideoUrl, headers: Map<String, String>): VideoPreviewMeta {
        val targetUrl = video.split?.video?.url ?: video.url
        val dropped = UpstreamClient.droppedRequestHeaders
        val cleanHeaders = LinkedHashMap<String, String>(headers.size + 1)
        for ((key, value) in headers) {
            if (key.lowercase(Locale.ROOT) !in dropped && value.isNotBlank()) {
                cleanHeaders[key] = value
            }
        }
        val cookie = runCatching { CookieManager.getInstance().getCookie(targetUrl) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
        if (cookie != null) {
            cleanHeaders["Cookie"] = cookie
        }

        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(targetUrl, cleanHeaders)
            extractFromRetriever(retriever, useIntrinsicDuration = true)
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun extractHls(
        context: Context,
        video: VideoUrl,
        headers: Map<String, String>
    ): VideoPreviewMeta {
        val client = UpstreamClient(
            publicOnly = true,
            cookieProvider = { url -> runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull() }
        )
        val firstText = client.fetchText(video.url, headers)
        val media = if (HlsPlaylist.isMaster(firstText.body)) {
            val variant = pickPreviewVariant(HlsPlaylist.parseMaster(firstText.body, firstText.finalUrl))
                ?: return VideoPreviewMeta()
            val mediaText = client.fetchText(variant.url, headers)
            HlsPlaylist.parseMedia(mediaText.body, mediaText.finalUrl)
        } else {
            HlsPlaylist.parseMedia(firstText.body, firstText.finalUrl)
        }

        val isLive = media.isLive
        val playlistDurationMs = if (!isLive && media.totalDurationSec > 0.0) {
            (media.totalDurationSec * 1000.0).toLong()
        } else {
            null
        }

        val firstSeg = media.segments.firstOrNull()
            ?: return VideoPreviewMeta(durationMs = playlistDurationMs, isLive = isLive)
        val keyMethod = firstSeg.key?.method
        if (keyMethod != null && !keyMethod.equals("NONE", ignoreCase = true)) {
            return VideoPreviewMeta(durationMs = playlistDurationMs, isLive = isLive)
        }

        val initMap = firstSeg.initMap
            ?: media.initSegmentUrl?.let { HlsInitMap(it, media.initByteRange) }
        val tmpDir = File(context.cacheDir, TMP_DIR_NAME).apply { mkdirs() }
        val ext = if (initMap != null) "mp4" else "ts"
        val tmpFile = File.createTempFile("thumb_", ".$ext", tmpDir)
        return try {
            var remaining = MAX_PREVIEW_BYTES
            var downloadedOk = true
            FileOutputStream(tmpFile).use { out ->
                if (initMap != null) {
                    val copiedInit = copyCapped(
                        client = client,
                        url = initMap.url,
                        headers = headers,
                        range = initMap.byteRange,
                        maxBytes = remaining,
                        out = out
                    )
                    if (copiedInit < 0L) {
                        downloadedOk = false
                    } else {
                        remaining -= copiedInit
                    }
                }
                if (downloadedOk) {
                    val copiedSeg = copyCapped(
                        client = client,
                        url = firstSeg.url,
                        headers = headers,
                        range = firstSeg.byteRange,
                        maxBytes = remaining,
                        out = out
                    )
                    if (copiedSeg <= 0L) {
                        downloadedOk = false
                    }
                }
            }
            if (!downloadedOk) {
                return VideoPreviewMeta(durationMs = playlistDurationMs, isLive = isLive)
            }

            val retriever = MediaMetadataRetriever()
            val frame = try {
                retriever.setDataSource(tmpFile.absolutePath)
                extractFromRetriever(retriever, useIntrinsicDuration = false).thumbnail
            } finally {
                runCatching { retriever.release() }
            }
            VideoPreviewMeta(
                thumbnail = frame,
                durationMs = playlistDurationMs,
                isLive = isLive
            )
        } finally {
            runCatching { tmpFile.delete() }
        }
    }

    private fun copyCapped(
        client: UpstreamClient,
        url: String,
        headers: Map<String, String>,
        range: LongRange?,
        maxBytes: Long,
        out: OutputStream
    ): Long {
        if (maxBytes <= 0L) return -1L
        val rangeHeader = range?.let { "bytes=${it.first}-${it.last}" }
        client.execute(url, headers, range = rangeHeader, timeoutMs = SEGMENT_TIMEOUT_MS).use { resp ->
            if (!resp.isSuccessful) return -1L
            val body = resp.body ?: return -1L
            val announced = body.contentLength()
            if (announced > maxBytes) return -1L
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            body.byteStream().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    total += read
                    if (total > maxBytes) return -1L
                    out.write(buffer, 0, read)
                }
            }
            return total
        }
    }

    private fun extractFromRetriever(
        retriever: MediaMetadataRetriever,
        useIntrinsicDuration: Boolean
    ): VideoPreviewMeta {
        val rawDuration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull()
            ?.takeIf { it > 0L }
        val durationMs = if (useIntrinsicDuration) rawDuration else null
        val sampleUs = when {
            rawDuration != null && rawDuration > 4_000L -> 2_000_000L
            rawDuration != null && rawDuration > 1_000L -> rawDuration * 250L
            else -> 0L
        }
        val frame = extractScaledFrame(retriever, sampleUs)
            ?: if (sampleUs != 0L) extractScaledFrame(retriever, 0L) else null
        return VideoPreviewMeta(thumbnail = frame, durationMs = durationMs, isLive = false)
    }

    private fun extractScaledFrame(retriever: MediaMetadataRetriever, timeUs: Long): Bitmap? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            retriever.getScaledFrameAtTime(
                timeUs,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                THUMB_WIDTH,
                THUMB_HEIGHT
            )
        } else {
            val raw = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: return null
            scaleDown(raw, THUMB_WIDTH, THUMB_HEIGHT)
        }

    private fun scaleDown(raw: Bitmap, maxWidth: Int, maxHeight: Int): Bitmap {
        if (raw.width <= 0 || raw.height <= 0) return raw
        val scale = minOf(
            maxWidth.toFloat() / raw.width.toFloat(),
            maxHeight.toFloat() / raw.height.toFloat(),
            1f
        )
        val targetW = (raw.width * scale).roundToInt().coerceAtLeast(1)
        val targetH = (raw.height * scale).roundToInt().coerceAtLeast(1)
        if (targetW == raw.width && targetH == raw.height) return raw
        val scaled = raw.scale(targetW, targetH)
        if (scaled !== raw) raw.recycle()
        return scaled
    }
}

/** Elige la variante HLS más liviana para extraer una miniatura rápida (prioriza 240p..480p con video). */
internal fun pickPreviewVariant(variants: List<HlsVariant>): HlsVariant? {
    if (variants.isEmpty()) return null
    val withVideo = variants.filter { variant ->
        val codecs = variant.codecs?.lowercase(Locale.ROOT).orEmpty()
        val audioOnlyCodec = codecs.isNotBlank() && codecs.split(',').all { token ->
            val trimmed = token.trim()
            trimmed.startsWith("mp4a") ||
                trimmed.startsWith("ac-3") ||
                trimmed.startsWith("ec-3") ||
                trimmed.startsWith("opus")
        }
        variant.height != null || !audioOnlyCodec
    }.ifEmpty { variants }

    val preferred = withVideo.filter { (it.height ?: 0) in 240..480 }
    val pool = if (preferred.isNotEmpty()) preferred else withVideo
    return pool.minWithOrNull(
        compareBy<HlsVariant> { if (it.bandwidth > 0L) it.bandwidth else Long.MAX_VALUE }
            .thenBy { it.height ?: Int.MAX_VALUE }
    ) ?: pool.firstOrNull()
}

/** Formatea una duración en milisegundos como `m:ss` o `h:mm:ss` (vacío si no es positiva). */
internal fun formatPreviewDuration(durationMs: Long): String {
    if (durationMs <= 0L) return ""
    val totalSec = durationMs / 1000L
    val hours = totalSec / 3600L
    val minutes = (totalSec % 3600L) / 60L
    val seconds = totalSec % 60L
    return if (hours > 0L) {
        String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.ROOT, "%d:%02d", minutes, seconds)
    }
}
