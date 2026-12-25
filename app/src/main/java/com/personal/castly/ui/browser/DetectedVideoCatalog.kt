package com.personal.castly.ui.browser

import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import java.net.URI

/**
 * Catálogo por página de los videos detectados (hasta [MAX_DETECTED_VIDEOS]), ordenado por
 * prioridad del protocolo y recencia, preservando la selección explícita del usuario.
 */
internal class DetectedVideoCatalog {

    private class Entry(val video: VideoUrl, val detectedAtMs: Long)

    private val lock = Any()
    private val entries = ArrayList<Entry>()
    private var selectedUrl: String? = null

    val videos: List<VideoUrl>
        get() = synchronized(lock) { entries.map { it.video } }

    val active: VideoUrl?
        get() = synchronized(lock) {
            selectedUrl?.let { url -> entries.firstOrNull { it.video.url == url }?.video }
                ?: entries.firstOrNull()?.video
        }

    fun onDetected(videoUrl: VideoUrl, nowMs: Long): Boolean = synchronized(lock) {
        val existingIdx = entries.indexOfFirst { it.video.url == videoUrl.url }
        if (existingIdx >= 0) {
            val cur = entries[existingIdx].video
            val betterType = if (priority(videoUrl.type) > priority(cur.type)) videoUrl.type else cur.type
            val betterFrame = cur.sourceFrame?.takeIf { it.startsWith("http", ignoreCase = true) }
                ?: videoUrl.sourceFrame?.takeIf { it.startsWith("http", ignoreCase = true) }
                ?: cur.sourceFrame
                ?: videoUrl.sourceFrame
            val mergedHeaders = if (videoUrl.headers.isNotEmpty()) cur.headers + videoUrl.headers else cur.headers
            val betterMaster = cur.isMasterPlaylist || videoUrl.isMasterPlaylist
            if (betterType == cur.type && mergedHeaders == cur.headers && betterFrame == cur.sourceFrame && betterMaster == cur.isMasterPlaylist) {
                return false
            }
            val updated = cur.copy(
                type = betterType,
                headers = mergedHeaders,
                sourceFrame = betterFrame,
                isMasterPlaylist = betterMaster
            )
            entries[existingIdx] = Entry(updated, entries[existingIdx].detectedAtMs)
            if (betterMaster && !cur.isMasterPlaylist) {
                absorbSubvariants(updated)
            }
            sortAndTrim()
            return true
        }

        // Los .mp4 en la carpeta de un DASH son sus pedazos: el manifiesto los nombra con una plantilla
        if (videoUrl.type == StreamType.MP4 && entries.any { it.video.type == StreamType.DASH && isInsideFolderOf(it.video.url, videoUrl.url) }) {
            return false
        }
        if (videoUrl.type == StreamType.DASH) {
            val pieces = entries.map { it.video }.filter { it.type == StreamType.MP4 && isInsideFolderOf(videoUrl.url, it.url) }.map { it.url }.toSet()
            entries.removeAll { it.video.url in pieces }
            if (selectedUrl in pieces) selectedUrl = videoUrl.url
        }

        if (videoUrl.type == StreamType.HLS) {
            // Si ya hay un master en la misma carpeta (o carpeta padre), cualquier variante posterior
            // (p. ej. cambio adaptativo de calidad pasados 8 s) pertenece al mismo stream y no se duplica.
            if (entries.any { it.video.type == StreamType.HLS && isSubvariantOfMaster(it.video, videoUrl) }) {
                return false
            }
            // Si llega el master después que sus variantes, reemplaza todas esas variantes previas.
            if (isMasterCandidate(videoUrl)) {
                val replaced = absorbSubvariants(videoUrl)
                if (replaced) {
                    entries += Entry(videoUrl, nowMs)
                    sortAndTrim()
                    return true
                }
            }
            val groupIdx = entries.indexOfFirst { existing ->
                existing.video.type == StreamType.HLS &&
                    nowMs - existing.detectedAtMs < HLS_GROUPING_WINDOW_MS &&
                    sameHostAndParentDir(existing.video.url, videoUrl.url)
            }
            if (groupIdx >= 0) {
                val existing = entries[groupIdx].video
                if (isMasterCandidate(videoUrl) && !isMasterCandidate(existing)) {
                    entries[groupIdx] = Entry(videoUrl, nowMs)
                    if (selectedUrl == existing.url) selectedUrl = videoUrl.url
                    sortAndTrim()
                    return true
                }
                return false
            }
        }

        entries += Entry(videoUrl, nowMs)
        sortAndTrim()
        return true
    }

    fun setResolved(videoUrl: VideoUrl, nowMs: Long) = synchronized(lock) {
        entries.clear()
        entries += Entry(videoUrl, nowMs)
        selectedUrl = null
    }

    fun select(url: String): Boolean = synchronized(lock) {
        if (entries.none { it.video.url == url }) return false
        selectedUrl = url
        true
    }

    fun remove(url: String): Boolean = synchronized(lock) {
        val removed = entries.removeAll { it.video.url == url }
        if (selectedUrl == url) selectedUrl = null
        removed
    }

    fun removeAll(urls: Set<String>): Boolean = synchronized(lock) {
        val removed = entries.removeAll { it.video.url in urls }
        if (selectedUrl in urls) selectedUrl = null
        removed
    }

    fun clear() = synchronized(lock) {
        entries.clear()
        selectedUrl = null
    }

    private fun absorbSubvariants(master: VideoUrl): Boolean {
        val subIndices = entries.indices.filter { idx ->
            val existing = entries[idx].video
            existing.url != master.url &&
                existing.type == StreamType.HLS &&
                isSubvariantOfMaster(master, existing)
        }
        if (subIndices.isEmpty()) return false
        val replacedUrls = subIndices.map { entries[it].video.url }.toSet()
        for (idx in subIndices.asReversed()) entries.removeAt(idx)
        if (selectedUrl in replacedUrls) selectedUrl = master.url
        return true
    }

    private fun sortAndTrim() {
        entries.sortWith(
            compareByDescending<Entry> { priority(it.video) }
                .thenByDescending { it.video.isMasterPlaylist }
                .thenByDescending { it.detectedAtMs }
        )
        while (entries.size > MAX_DETECTED_VIDEOS) {
            val dropIdx = entries.indexOfLast { it.video.url != selectedUrl }
            if (dropIdx >= 0) entries.removeAt(dropIdx) else break
        }
    }

    companion object {
        const val MAX_DETECTED_VIDEOS = 12
        const val HLS_GROUPING_WINDOW_MS = 8_000L

        /** Una página suele ofrecer el mismo video en MP4 y en OGG o WebM: el MP4 es el que abren todas las TV. */
        internal fun priority(video: VideoUrl): Int =
            if (video.type == StreamType.MP4 && video.alternativeContainer != null) 1 else priority(video.type)

        internal fun priority(type: StreamType): Int = when (type) {
            StreamType.WEBSOCKET -> 4
            StreamType.HLS, StreamType.DASH -> 3
            StreamType.MP4 -> 2
            StreamType.UNKNOWN -> 0
        }

        private fun looksExplicitlyMaster(url: String): Boolean {
            val file = url.substringBefore('?').substringBefore('#').substringAfterLast('/').lowercase()
            return "master" in file
        }

        private fun looksLikeMasterPlaylist(url: String): Boolean {
            val path = url.substringBefore('?').substringBefore('#').lowercase()
            return "master" in path || "playlist" in path
        }

        private fun isMasterCandidate(video: VideoUrl): Boolean =
            video.isMasterPlaylist || looksLikeMasterPlaylist(video.url)

        internal fun isSubvariantOfMaster(masterUrl: String, candidateUrl: String): Boolean =
            isSubvariantOfMaster(VideoUrl(masterUrl, StreamType.HLS), VideoUrl(candidateUrl, StreamType.HLS))

        internal fun isSubvariantOfMaster(master: VideoUrl, candidate: VideoUrl): Boolean {
            if (!isMasterCandidate(master) || candidate.isMasterPlaylist) return false
            val m = hostAndParentDir(master.url) ?: return false
            val c = hostAndParentDir(candidate.url) ?: return false
            if (m.first != c.first) return false
            val masterDir = m.second
            val candDir = c.second
            if (candDir == masterDir) {
                return if (master.isMasterPlaylist || looksExplicitlyMaster(master.url)) !looksExplicitlyMaster(candidate.url)
                else !looksLikeMasterPlaylist(candidate.url)
            }
            // Subcarpeta del master (p. ej. /<id>/2/streamPlaylist-live.m3u8 o /audio/streamPlaylist-live.m3u8):
            // es variante/pista del mismo stream aunque el nombre incluya "playlist".
            return candDir.startsWith("$masterDir/") && !looksExplicitlyMaster(candidate.url)
        }

        private fun isInsideFolderOf(manifestUrl: String, candidateUrl: String): Boolean {
            val m = hostAndParentDir(manifestUrl) ?: return false
            val c = hostAndParentDir(candidateUrl) ?: return false
            return m.first == c.first && (c.second == m.second || c.second.startsWith("${m.second}/"))
        }

        internal fun sameHostAndParentDir(a: String, b: String): Boolean {
            val pa = hostAndParentDir(a) ?: return false
            val pb = hostAndParentDir(b) ?: return false
            return pa == pb
        }

        private fun hostAndParentDir(url: String): Pair<String, String>? = runCatching {
            val uri = URI(url.trim())
            val host = uri.host?.lowercase() ?: return@runCatching null
            val path = uri.rawPath.orEmpty()
            val dir = path.substringBeforeLast('/', "")
            host to dir
        }.getOrNull()
    }
}

/** Decide si una navegación o recarga debe vaciar la lista de videos detectados de la pestaña. */
internal fun shouldClearCatalogOnNavigation(
    previousUrl: String,
    nextUrl: String?,
    isReload: Boolean,
    hasDirectVideoMatch: Boolean
): Boolean {
    if (hasDirectVideoMatch) return false
    if (isReload) return true
    if (previousUrl.isBlank() || nextUrl.isNullOrBlank()) return false
    return pageIdentity(previousUrl) != pageIdentity(nextUrl)
}

internal fun pageIdentity(url: String): String {
    val withoutHash = url.trim().substringBefore('#')
    val parsed = runCatching { URI(withoutHash) }.getOrNull() ?: return withoutHash
    val scheme = parsed.scheme?.lowercase() ?: return withoutHash
    val host = parsed.host?.lowercase() ?: return withoutHash
    val port = if (parsed.port > 0) ":${parsed.port}" else ""
    val rawPath = parsed.rawPath.orEmpty().let { p -> if (p.length > 1) p.trimEnd('/') else p }
    val query = parsed.rawQuery?.let { "?$it" }.orEmpty()
    return "$scheme://$host$port$rawPath$query"
}
