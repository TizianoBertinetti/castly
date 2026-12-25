package com.personal.castly.core.resolver

import com.personal.castly.core.resolver.PageVideoResolver.ResolveException
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.SubtitleTrack
import com.personal.castly.core.sniffer.VideoUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** Lo común de los resolvers que leen el JSON del player de cada sitio (sin depender de org.json). */
internal object PlayerJson {

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0 Safari/537.36"

    /** Primer valor de texto de [key] a partir de [from]. */
    fun string(json: String, key: String, from: Int = 0): String? =
        Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(json, from)?.groupValues?.get(1)?.let { unescape(it) }

    fun unescape(s: String): String {
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c != '\\' || i + 1 >= s.length) { out.append(c); i++; continue }
            when (val n = s[i + 1]) {
                'u' -> {
                    s.substring(i + 2, minOf(i + 6, s.length)).toIntOrNull(16)?.let { out.append(it.toChar()) }
                    i += 6
                    continue
                }
                'n' -> out.append('\n')
                't' -> out.append('\t')
                else -> out.append(n)
            }
            i += 2
        }
        return out.toString()
    }
}

/**
 * Dailymotion: el JSON del player (player/metadata/video/<id>) trae el master HLS en qualities.auto.
 * El CDN pide las cookies que da ese mismo pedido (v1st, ts...): sin ellas contesta 403.
 */
internal object DailymotionResolver {

    fun resolve(id: String): VideoUrl? {
        val request = Request.Builder()
            .url("https://www.dailymotion.com/player/metadata/video/$id")
            .header("User-Agent", PlayerJson.USER_AGENT)
            .header("Referer", "https://www.dailymotion.com/")
            .build()
        val (json, cookies) = PlayerJson.client.newCall(request).execute().use { resp ->
            val cookies = resp.headers("Set-Cookie").map { it.substringBefore(';') }.filter { '=' in it }
            (resp.body?.string() ?: "") to cookies
        }
        val url = extract(json) ?: return null
        val headers = buildMap {
            put("User-Agent", PlayerJson.USER_AGENT)
            put("Referer", "https://www.dailymotion.com/")
            if (cookies.isNotEmpty()) put("Cookie", cookies.joinToString("; "))
        }
        return VideoUrl(url = url, type = StreamType.HLS, headers = headers, title = PlayerJson.string(json, "title"), sourceFrame = "dailymotion")
    }

    /** El master HLS, o el motivo si el sitio dice que no. */
    internal fun extract(json: String): String? {
        val error = Regex("\"error\"\\s*:\\s*\\{").find(json)
        if (error != null) {
            val message = PlayerJson.string(json, "message", error.range.first).orEmpty()
            throw ResolveException(
                if ("password" in message.lowercase()) "Este video de Dailymotion tiene contraseña."
                else "Dailymotion no tiene este video (lo borraron o es privado)."
            )
        }
        val auto = json.indexOf("\"auto\"").takeIf { it >= 0 } ?: return null
        return PlayerJson.string(json, "url", auto)
    }
}

/**
 * Vimeo: el JSON del player (player.vimeo.com/video/<id>/config) trae el HLS (y a veces MP4). Cada
 * vez más videos vienen con DRM: esos no se pueden mandar al TV y se avisa.
 */
internal object VimeoResolver {

    internal fun safeReferer(pageUrl: String): String {
        if (pageUrl.contains("player.vimeo.com", ignoreCase = true)) return "https://vimeo.com/"
        val asciiUrl = pageUrl.trim().toHttpUrlOrNull()?.toString() ?: return "https://vimeo.com/"
        return if (asciiUrl.all { it.code in 0x20..0x7E && it.code != 0x7F }) asciiUrl else "https://vimeo.com/"
    }

    fun resolve(id: String, pageUrl: String): VideoUrl? {
        // Los videos embebidos solo se dejan ver desde la página que los embebe
        val referer = safeReferer(pageUrl)
        val request = Request.Builder()
            .url("https://player.vimeo.com/video/$id/config" + PageVideoResolver.vimeoHash(pageUrl)?.let { "?h=$it" }.orEmpty())
            .header("User-Agent", PlayerJson.USER_AGENT)
            .header("Referer", referer)
            .build()
        val json = PlayerJson.client.newCall(request).execute().use { resp ->
            when (resp.code) {
                403 -> throw ResolveException("Vimeo no deja ver este video fuera de la página donde está publicado.")
                404 -> throw ResolveException("Este video de Vimeo no existe o es privado.")
            }
            resp.body?.string() ?: ""
        }
        val url = extract(json) ?: return null
        return VideoUrl(
            url = url,
            type = PageVideoResolver.streamTypeOf(url),
            headers = mapOf("User-Agent" to PlayerJson.USER_AGENT, "Referer" to "https://player.vimeo.com/"),
            title = PlayerJson.string(json, "title", json.indexOf("\"video\"").coerceAtLeast(0)),
            sourceFrame = "vimeo",
            subtitles = subtitles(json)
        )
    }

    /** El MP4 de mejor calidad si hay; si no, el HLS del CDN por defecto. */
    internal fun extract(json: String): String? {
        val progressive = Regex("\"progressive\"\\s*:\\s*\\[(.*?)]", RegexOption.DOT_MATCHES_ALL).find(json)?.groupValues?.get(1).orEmpty()
        Regex("\\{[^{}]*}").findAll(progressive)
            .mapNotNull { m -> PlayerJson.string(m.value, "url")?.let { it to (PlayerJson.string(m.value, "quality")?.filter(Char::isDigit)?.toIntOrNull() ?: 0) } }
            .filter { (_, height) -> height <= 1080 }
            .maxByOrNull { it.second }
            ?.let { return it.first }

        val hls = json.indexOf("\"hls\"").takeIf { it >= 0 } ?: return null
        val cdn = PlayerJson.string(json, "default_cdn", hls)
        // La entrada del CDN ("akfire":{...}), no el valor de default_cdn, que tiene el mismo texto
        val cdnStart = cdn?.let { Regex("\"${Regex.escape(it)}\"\\s*:\\s*\\{").find(json, hls)?.range?.first } ?: hls
        val url = PlayerJson.string(json, "url", cdnStart) ?: return null
        if ("/drm/" in url || "SAMPLE-AES" in url) {
            throw ResolveException("Vimeo protege este video con DRM: no se puede mandar al TV.")
        }
        return url
    }

    private fun subtitles(json: String): List<SubtitleTrack> {
        val tracks = Regex("\"text_tracks\"\\s*:\\s*\\[(.*?)]", RegexOption.DOT_MATCHES_ALL).find(json)?.groupValues?.get(1) ?: return emptyList()
        return Regex("\\{[^{}]*}").findAll(tracks).mapNotNull { m ->
            val url = PlayerJson.string(m.value, "url") ?: return@mapNotNull null
            val absolute = if (url.startsWith("/")) "https://vimeo.com$url" else url
            SubtitleTrack(absolute, PlayerJson.string(m.value, "lang"), PlayerJson.string(m.value, "label"))
        }.toList()
    }
}
