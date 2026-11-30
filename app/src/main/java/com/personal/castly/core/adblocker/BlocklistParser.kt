package com.personal.castly.core.adblocker

import android.content.Context
import android.util.Log
import java.io.File
import java.io.Reader

/**
 * Parser de blocklists. Acepta formato "hosts" y lista de dominios:
 *   0.0.0.0 dominio.com / 127.0.0.1 dominio.com
 *   dominio.com
 *   # comentario (también al final de la línea)
 *
 * Las listas grandes tienen ~200 mil líneas: nada de Regex por línea.
 */
object BlocklistParser {

    private const val TAG = "BlocklistParser"

    fun parseFromAssets(context: Context, assetPath: String, into: MutableSet<String> = HashSet()): Set<String> =
        try {
            context.assets.open(assetPath).reader().use { parse(it, into) }
        } catch (e: Exception) {
            Log.e(TAG, "Error parseando $assetPath: ${e.message}")
            into
        }

    fun parseFile(file: File, into: MutableSet<String> = HashSet()): Set<String> =
        file.reader().use { parse(it, into) }

    fun parseFromString(content: String): Set<String> = parse(content.reader(), HashSet())

    fun parse(reader: Reader, into: MutableSet<String>): Set<String> {
        reader.buffered().useLines { lines -> lines.forEach { line -> extractHostname(line)?.let(into::add) } }
        return into
    }

    internal fun extractHostname(line: String): String? {
        val content = line.substringBefore('#').trim()
        if (content.isEmpty()) return null
        // "IP hostname": quedarse con el segundo campo
        val space = content.indexOfFirst { it == ' ' || it == '\t' }
        val host = (if (space < 0) content else content.substring(space).trim().substringBefore(' ').substringBefore('\t'))
            .lowercase()
        if (host == "localhost" || host == "broadcasthost" || host == "local") return null
        return host.takeIf { isValidHostname(it) }
    }

    private fun isValidHostname(host: String): Boolean {
        if (host.length !in 3..253 || !host.contains('.')) return false
        if (host.first() == '.' || host.last() == '.' || host.first() == '-' || host.last() == '-') return false
        var allDigits = true
        for (c in host) {
            val ok = c in 'a'..'z' || c in '0'..'9' || c == '.' || c == '-' || c == '_'
            if (!ok) return false
            if (c != '.' && c !in '0'..'9') allDigits = false
        }
        return !allDigits // una IP suelta no es un dominio
    }
}
