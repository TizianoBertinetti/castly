package com.personal.castly

import com.personal.castly.core.stream.LocalMediaReader
import java.util.Locale

/**
 * Lo que llega por "Compartir" o "Abrir con" desde otra app. Muchas mandan el título junto con
 * el link ("Mirá esto https://sitio.com/peli"), así que se busca la primera dirección dentro del texto.
 */
object SharedLink {

    private val URL = Regex("""https?://[^\s<>"]+""", RegexOption.IGNORE_CASE)

    /** Primera URL del texto compartido, o null si no trae ninguna. */
    fun find(text: String?): String? =
        text?.let { URL.find(it) }?.value?.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '\'')

    /** true si el URI recibido corresponde a un video local (`content://` o `file://`) soportado. */
    fun isSupportedSharedVideo(scheme: String?, mimeType: String?, fileName: String?): Boolean {
        val validScheme = scheme.equals("content", ignoreCase = true) || scheme.equals("file", ignoreCase = true)
        if (!validScheme) return false
        val cleanMime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        if (cleanMime != null && cleanMime.startsWith("video/")) return true
        return LocalMediaReader.mimeForExtension(fileName) != null
    }
}
