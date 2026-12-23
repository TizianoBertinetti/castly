package com.personal.castly.core.stream

import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.security.MessageDigest

/**
 * Playlists HLS que la página arma en memoria (un `blob:` o `data:`) y que no existen en ningún
 * servidor. El script de detección pasa el texto y acá se guarda con una dirección inventada, que
 * [interceptor] contesta: así el resto de la app los trata como a cualquier otro playlist.
 *
 * Lo que apunten adentro se baja con el cliente de siempre, que no llega a la red local (S-2).
 */
internal object InlinePlaylists {

    /** `.invalid` está reservado: nunca es un sitio de verdad. */
    private const val HOST = "playlist.castly.invalid"
    private const val MAX_CHARS = 2_000_000
    private const val MAX_ENTRIES = 24
    private val M3U8 = "application/vnd.apple.mpegurl".toMediaType()

    private val entries = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > MAX_ENTRIES
    }

    fun isInline(url: String): Boolean = url.startsWith("https://$HOST/")

    /** Guarda [text] y devuelve su dirección; null si no es un playlist que se pueda bajar desde acá. */
    fun register(text: String): String? {
        val body = text.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (body.length > MAX_CHARS || !body.startsWith("#EXTM3U")) return null
        // Un playlist en memoria no tiene carpeta: todo lo que nombra tiene que venir completo
        val links = body.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toList()
        if (links.isEmpty() || links.any { !it.startsWith("http://", true) && !it.startsWith("https://", true) }) return null
        val id = MessageDigest.getInstance("SHA-256").digest(body.toByteArray()).take(12).joinToString("") { "%02x".format(it) }
        val url = "https://$HOST/$id.m3u8"
        synchronized(entries) { entries[url] = body }
        return url
    }

    val interceptor = Interceptor { chain ->
        val request = chain.request()
        if (request.url.host != HOST) return@Interceptor chain.proceed(request)
        val body = synchronized(entries) { entries[request.url.toString()] }
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(if (body != null) 200 else 410)
            .message(if (body != null) "OK" else "Gone")
            .body(body.orEmpty().toResponseBody(M3U8))
            .build()
    }
}
