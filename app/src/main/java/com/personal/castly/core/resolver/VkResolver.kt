package com.personal.castly.core.resolver

import com.personal.castly.core.sniffer.VideoUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * VK: la página de embed (video_ext.php) trae los links del video en un JSON
 * (hls_ondemand, hls, url1080…url144 o mp4_720…mp4_144).
 */
internal object VkResolver {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
    private val QUALITY_KEYS = listOf("url1080", "mp4_1080", "url720", "mp4_720", "url480", "mp4_480", "url360", "mp4_360", "url240", "mp4_240", "url144", "mp4_144")

    fun resolve(ownerId: String, videoId: String): VideoUrl? {
        val request = Request.Builder()
            .url("https://vk.com/video_ext.php?oid=$ownerId&id=$videoId&hd=2")
            .header("User-Agent", USER_AGENT)
            .build()
        val html = client.newCall(request).execute().use { if (it.isSuccessful) it.body?.string() else null } ?: return null
        val url = extract(html) ?: return null
        return VideoUrl(url = url, type = PageVideoResolver.streamTypeOf(url), sourceFrame = "vk")
    }

    /** Mejor link del JSON del player: el mp4 de mayor calidad y, si no hay, el HLS (vivos). */
    internal fun extract(html: String): String? {
        val text = html.replace("\\/", "/")
        fun field(key: String) = Regex("\"$key\"\\s*:\\s*\"(https?://[^\"]+)\"").find(text)?.groupValues?.get(1)
        return QUALITY_KEYS.firstNotNullOfOrNull { field(it) } ?: field("hls_ondemand") ?: field("hls")
    }
}
