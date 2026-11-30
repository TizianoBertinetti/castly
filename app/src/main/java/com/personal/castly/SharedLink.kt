package com.personal.castly

/**
 * Lo que llega por "Compartir" desde otra app. Muchas mandan el título junto con el link
 * ("Mirá esto https://sitio.com/peli"), así que se busca la primera dirección dentro del texto.
 */
object SharedLink {

    private val URL = Regex("""https?://[^\s<>"]+""", RegexOption.IGNORE_CASE)

    /** Primera URL del texto compartido, o null si no trae ninguna. */
    fun find(text: String?): String? =
        text?.let { URL.find(it) }?.value?.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '\'')
}
