package com.personal.castly.core.resolver

import com.personal.castly.core.sniffer.VideoUrl

/**
 * Castly no resuelve YouTube (por los términos de uso de YouTube).
 * Los videos de YouTube no se castean; el resto de los sitios funciona igual.
 */
internal object YoutubeResolver {
    fun resolve(@Suppress("UNUSED_PARAMETER") pageUrl: String): VideoUrl? =
        throw PageVideoResolver.ResolveException("Esta versión de Castly no manda videos de YouTube al TV.")

    fun explain(@Suppress("UNUSED_PARAMETER") name: String, @Suppress("UNUSED_PARAMETER") e: Throwable): String? = null
}
