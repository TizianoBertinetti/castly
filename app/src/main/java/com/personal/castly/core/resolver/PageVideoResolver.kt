package com.personal.castly.core.resolver

import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException

/**
 * YouTube, VK, Dailymotion y Vimeo no dejan ver el video en la red (YouTube arma el stream con MSE
 * y URLs cifradas): al abrir una de sus páginas de video se pide el stream real y se lo trata como
 * detectado. Cada sitio tiene su resolver; sumar uno es agregarlo a [Site] y a [resolve].
 */
object PageVideoResolver {

    enum class Site(val displayName: String) { YOUTUBE("YouTube"), VK("VK"), DAILYMOTION("Dailymotion"), VIMEO("Vimeo") }

    /** Qué salió de pedir el video: el stream, o por qué no se pudo (para decírselo al usuario). */
    sealed class Resolution {
        data class Found(val video: VideoUrl) : Resolution()
        data class Failed(val message: String) : Resolution()
    }

    /** Falla con un motivo ya pensado para el usuario. */
    internal class ResolveException(message: String) : IOException(message)

    private val YOUTUBE_HOSTS = setOf("youtube.com", "m.youtube.com", "www.youtube.com", "music.youtube.com", "youtu.be")
    private val VK_HOSTS = setOf("vk.com", "m.vk.com", "vk.ru", "m.vk.ru", "vkvideo.ru", "m.vkvideo.ru")
    private val DAILYMOTION_HOSTS = setOf("dailymotion.com", "www.dailymotion.com", "m.dailymotion.com", "dai.ly", "geo.dailymotion.com")
    private val VIMEO_HOSTS = setOf("vimeo.com", "www.vimeo.com", "player.vimeo.com")

    private val YOUTUBE_ID = Regex("""^[A-Za-z0-9_-]{11}$""")
    private val VK_VIDEO = Regex("""video(-?\d+)_(\d+)""")
    private val DAILYMOTION_ID = Regex("""^x[a-z0-9]{5,9}$""")
    private val VIMEO_COLLECTIONS = setOf("showcase", "album", "event", "groups")
    private val VIMEO_ID = Regex("""^\d{5,12}$""")

    /** De qué sitio es la página de un video concreto (no la portada ni un canal), o null. */
    fun siteOf(pageUrl: String?): Site? = when {
        pageUrl == null -> null
        youtubeId(pageUrl) != null -> Site.YOUTUBE
        vkVideo(pageUrl) != null -> Site.VK
        dailymotionId(pageUrl) != null -> Site.DAILYMOTION
        vimeoId(pageUrl) != null -> Site.VIMEO
        else -> null
    }

    /**
     * Qué video es, sin importar cómo esté escrita la dirección (la misma página puede traer otros
     * parámetros o el dominio móvil). null si no es de un sitio conocido.
     */
    fun videoKey(pageUrl: String?): String? = when (siteOf(pageUrl)) {
        null -> null
        Site.YOUTUBE -> "youtube:${youtubeId(pageUrl!!)}"
        Site.VK -> "vk:${vkVideo(pageUrl!!)}"
        Site.DAILYMOTION -> "dailymotion:${dailymotionId(pageUrl!!)}"
        Site.VIMEO -> "vimeo:${vimeoId(pageUrl!!)}"
    }

    fun youtubeId(pageUrl: String): String? {
        val (host, path, query) = split(pageUrl) ?: return null
        if (host !in YOUTUBE_HOSTS) return null
        val id = when {
            host == "youtu.be" -> path.trim('/').substringBefore('/')
            path == "/watch" -> query["v"]
            else -> listOf("/shorts/", "/live/", "/embed/").firstNotNullOfOrNull { prefix ->
                path.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)?.substringBefore('/')
            }
        }
        return id?.takeIf { YOUTUBE_ID.matches(it) }
    }

    /** (dueño, id) del video de VK: sirve /video-123_456, /video?z=video-123_456 y vkvideo.ru/video-123_456. */
    fun vkVideo(pageUrl: String): Pair<String, String>? {
        val (host, path, query) = split(pageUrl) ?: return null
        if (host !in VK_HOSTS || !path.startsWith("/video")) return null
        val match = VK_VIDEO.find(path) ?: VK_VIDEO.find(query["z"] ?: query["w"] ?: "") ?: return null
        return match.groupValues[1] to match.groupValues[2]
    }

    /** dailymotion.com/video/x8abcd, dai.ly/x8abcd, el player embebido (?video=x8abcd). */
    fun dailymotionId(pageUrl: String): String? {
        val (host, path, query) = split(pageUrl) ?: return null
        if (host !in DAILYMOTION_HOSTS) return null
        val id = when {
            host == "dai.ly" -> path.trim('/').substringBefore('/')
            path.startsWith("/video/") -> path.removePrefix("/video/").substringBefore('/').substringBefore('_')
            path.startsWith("/embed/video/") -> path.removePrefix("/embed/video/").substringBefore('/')
            else -> query["video"]
        }
        return id?.lowercase()?.takeIf { DAILYMOTION_ID.matches(it) }
    }

    /** La clave de los videos no listados: vimeo.com/123456/abcdef0123 o player.vimeo.com/video/123456?h=abcdef0123. */
    internal fun vimeoHash(pageUrl: String): String? {
        val id = vimeoId(pageUrl) ?: return null
        val (_, path, query) = split(pageUrl) ?: return null
        val hash = query["h"] ?: path.trim('/').split('/').let { it.getOrNull(it.lastIndexOf(id) + 1) }
        return hash?.takeIf { Regex("[0-9a-f]{6,20}").matches(it) }
    }

    /** vimeo.com/123456, vimeo.com/canal/123456, player.vimeo.com/video/123456. */
    fun vimeoId(pageUrl: String): String? {
        val (host, path, _) = split(pageUrl) ?: return null
        if (host !in VIMEO_HOSTS) return null
        val parts = path.trim('/').split('/')
        val id = if (host == "player.vimeo.com") {
            parts.getOrNull(1).takeIf { parts.firstOrNull() == "video" }
        } else {
            // El número de una colección no es el de un video
            val at = parts.indexOfLast { VIMEO_ID.matches(it) }
            parts.getOrNull(at)?.takeIf { parts.getOrNull(at - 1) !in VIMEO_COLLECTIONS }
        }
        return id?.takeIf { VIMEO_ID.matches(it) }
    }

    /** El stream real de la página, o por qué no se pudo sacar (privado, borrado, el sitio cambió). */
    suspend fun resolve(pageUrl: String): Resolution = withContext(Dispatchers.IO) {
        val site = siteOf(pageUrl) ?: return@withContext Resolution.Failed("Esta página no es de un video")
        try {
            val video = when (site) {
                Site.YOUTUBE -> YoutubeResolver.resolve(pageUrl)
                Site.VK -> vkVideo(pageUrl)?.let { (oid, id) -> VkResolver.resolve(oid, id) }
                Site.DAILYMOTION -> dailymotionId(pageUrl)?.let { DailymotionResolver.resolve(it) }
                Site.VIMEO -> vimeoId(pageUrl)?.let { VimeoResolver.resolve(it, pageUrl) }
            }
            if (video == null) Resolution.Failed("No se pudo obtener este video de ${site.displayName}.")
            else Resolution.Found(video.copy(pageUrl = pageUrl))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Resolution.Failed(explain(site, e))
        } catch (e: LinkageError) {
            Resolution.Failed(explain(site, e))
        }
    }

    /** El motivo en palabras del usuario; lo que no se reconoce suele ser que el sitio cambió. */
    internal fun explain(site: Site, e: Throwable): String {
        val name = site.displayName
        if (e is ResolveException) return e.message.orEmpty()
        YoutubeResolver.explain(name, e)?.let { return it }
        return when (e) {
            is IOException -> "No se pudo conectar con $name. Revisá la conexión y probá de nuevo."
            else -> "No se pudo obtener este video de $name. Puede que el sitio haya cambiado: si pasa con todos los videos, hay que actualizar la app."
        }
    }

    internal fun streamTypeOf(url: String): StreamType {
        val path = url.substringBefore('?').lowercase()
        return if (path.endsWith(".m3u8")) StreamType.HLS else StreamType.MP4
    }

    private data class Parts(val host: String, val path: String, val query: Map<String, String>)

    private fun split(url: String): Parts? {
        val httpUrl = url.trim().toHttpUrlOrNull() ?: return null
        val host = httpUrl.host.lowercase()
        val query = httpUrl.queryParameterNames.associateWith { name -> httpUrl.queryParameter(name).orEmpty() }
        return Parts(host, httpUrl.encodedPath, query)
    }
}
