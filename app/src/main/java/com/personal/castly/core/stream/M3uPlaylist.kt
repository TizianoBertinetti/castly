package com.personal.castly.core.stream

import com.personal.castly.core.sniffer.VideoSnifferClient
import com.personal.castly.core.sniffer.VideoUrl
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/** Canal IPTV extraído de una lista `.m3u` / `.m3u8`. */
data class IptvChannel(
    val name: String,
    val url: String,
    val group: String? = null,
    val logoUrl: String? = null,
    val userAgent: String? = null,
    val referer: String? = null
) {
    /** Convierte el canal a [VideoUrl]; sin extensión conocida queda [StreamType.UNKNOWN] para sondeo automático. */
    fun toVideoUrl(): VideoUrl {
        val headers = buildMap {
            userAgent?.trim()?.takeIf { it.isNotEmpty() }?.let { put("User-Agent", it) }
            referer?.trim()?.takeIf { it.isNotEmpty() }?.let { put("Referer", it) }
        }
        return VideoUrl(
            url = url,
            type = VideoSnifferClient.detectStreamType(url),
            headers = headers,
            title = name
        )
    }
}

/** Parser JVM puro de listas de canales IPTV en formato `#EXTM3U` / `#EXTINF`. */
object M3uPlaylist {

    const val MAX_CHANNELS = 5_000

    sealed class ParseResult {
        data class Success(val channels: List<IptvChannel>, val truncated: Boolean = false) : ParseResult()
        data object IsSingleHlsStream : ParseResult()
        data object Empty : ParseResult()
    }

    private val ATTR_REGEX = Regex("""([A-Za-z0-9_-]+)\s*=\s*"([^"]*)"""")

    /** Distingue un playlist de video HLS (master o media) de una lista de canales IPTV. */
    fun isHlsMediaOrMasterPlaylist(text: String): Boolean {
        val clean = text.replace("\uFEFF", "")
        for (rawLine in clean.lineSequence()) {
            val line = rawLine.trimStart()
            if (line.startsWith("#EXT-X-TARGETDURATION", ignoreCase = true) ||
                line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true) ||
                line.startsWith("#EXT-X-MEDIA-SEQUENCE", ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    fun parse(text: String, baseUrl: String? = null): ParseResult {
        val clean = text.replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n')
        if (isHlsMediaOrMasterPlaylist(clean)) return ParseResult.IsSingleHlsStream

        val parsedBase = baseUrl?.trim()?.takeIf { isPublicHttpUrl(it) }?.let { runCatching { URI(it) }.getOrNull() }
        val channels = ArrayList<IptvChannel>()
        val seenUrls = HashSet<String>()
        var truncated = false

        var pendingName: String? = null
        var pendingGroup: String? = null
        var pendingLogo: String? = null
        var pendingUa: String? = null
        var pendingReferer: String? = null

        fun resetPending() {
            pendingName = null
            pendingGroup = null
            pendingLogo = null
            pendingUa = null
            pendingReferer = null
        }

        for (rawLine in clean.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            if (line.startsWith("#")) {
                when {
                    line.startsWith("#EXTINF:", ignoreCase = true) -> {
                        val (attrs, title) = parseExtInf(line.substringAfter(':'))
                        pendingName = title ?: attrs["tvg-name"]?.trim()?.ifEmpty { null }
                        attrs["group-title"]?.trim()?.ifEmpty { null }?.let { pendingGroup = it }
                        attrs["tvg-logo"]?.trim()?.takeIf { isPublicHttpUrl(it) }?.let { pendingLogo = it }
                        (attrs["http-user-agent"] ?: attrs["user-agent"])?.trim()?.ifEmpty { null }?.let { pendingUa = it }
                        (attrs["http-referrer"] ?: attrs["http-referer"] ?: attrs["referrer"] ?: attrs["referer"])
                            ?.trim()?.ifEmpty { null }?.let { pendingReferer = it }
                    }
                    line.startsWith("#EXTGRP:", ignoreCase = true) -> {
                        line.substringAfter(':').trim().ifEmpty { null }?.let { pendingGroup = it }
                    }
                    line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                        val opt = line.substringAfter(':').trim()
                        val eq = opt.indexOf('=')
                        if (eq > 0) {
                            val k = opt.substring(0, eq).trim().lowercase(Locale.ROOT)
                            val v = opt.substring(eq + 1).trim().ifEmpty { null }
                            when (k) {
                                "http-user-agent" -> if (v != null) pendingUa = v
                                "http-referrer", "http-referer" -> if (v != null) pendingReferer = v
                            }
                        }
                    }
                }
                continue
            }

            val pipeIdx = line.indexOf('|')
            val rawUrlPart = (if (pipeIdx >= 0) line.substring(0, pipeIdx) else line).trim()
            val pipeParams = if (pipeIdx >= 0) parsePipeHeaders(line.substring(pipeIdx + 1)) else emptyMap()
            val resolvedUrl = resolveCandidateUrl(rawUrlPart, parsedBase)

            if (resolvedUrl != null && isPublicHttpUrl(resolvedUrl) && seenUrls.add(resolvedUrl)) {
                if (channels.size >= MAX_CHANNELS) {
                    truncated = true
                    resetPending()
                    break
                }
                val finalUa = pipeParams["user-agent"] ?: pendingUa
                val finalReferer = pipeParams["referer"] ?: pipeParams["referrer"] ?: pendingReferer
                val channelName = pendingName ?: fallbackNameFor(resolvedUrl)
                channels += IptvChannel(
                    name = channelName,
                    url = resolvedUrl,
                    group = pendingGroup,
                    logoUrl = pendingLogo,
                    userAgent = finalUa,
                    referer = finalReferer
                )
            }
            resetPending()
        }

        return if (channels.isEmpty()) ParseResult.Empty else ParseResult.Success(channels, truncated)
    }

    internal fun isPublicHttpUrl(url: String): Boolean {
        val trimmed = url.trim()
        val isHttp = trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)
        return isHttp && VideoSnifferClient.isPublicMediaUrl(trimmed)
    }

    private fun parseExtInf(rest: String): Pair<Map<String, String>, String?> {
        var inQuotes = false
        var splitIdx = -1
        for (i in rest.indices) {
            val c = rest[i]
            if (c == '"' && (i == 0 || rest[i - 1] != '\\')) {
                inQuotes = !inQuotes
            } else if (c == ',' && !inQuotes) {
                splitIdx = i
                break
            }
        }
        val metaPart = if (splitIdx >= 0) rest.substring(0, splitIdx) else rest
        val titlePart = if (splitIdx >= 0) rest.substring(splitIdx + 1).trim().ifEmpty { null } else null
        val attrs = HashMap<String, String>()
        for (match in ATTR_REGEX.findAll(metaPart)) {
            attrs[match.groupValues[1].lowercase(Locale.ROOT)] = match.groupValues[2]
        }
        return attrs to titlePart
    }

    private fun parsePipeHeaders(query: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val key = pair.substring(0, eq).trim().lowercase(Locale.ROOT)
            val rawVal = pair.substring(eq + 1).trim()
            val decoded = runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal).trim()
            if (decoded.isNotEmpty()) out[key] = decoded
        }
        return out
    }

    private fun resolveCandidateUrl(rawUrl: String, baseUri: URI?): String? {
        if (rawUrl.isEmpty()) return null
        if (rawUrl.contains("://")) return rawUrl
        return baseUri?.let { runCatching { it.resolve(rawUrl).toString() }.getOrNull() }
    }

    private fun fallbackNameFor(url: String): String {
        val clean = url.substringBefore('?').substringBefore('#')
        val last = clean.substringAfterLast('/').substringBeforeLast('.').trim()
        if (last.isNotEmpty() && !last.contains(':')) return last
        return runCatching { URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Canal"
    }
}
