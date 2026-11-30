package com.personal.castly.core.adblocker

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Lista de bloqueo descargada y guardada en el celular. Por defecto HaGeZi Pro (~200 mil dominios
 * de publicidad, pop-ups y rastreo, mantenida al día): cubre las redes de pop-unders de los sitios
 * de pelis y fútbol, que cambian de dominio seguido y una lista fija en la app no alcanza.
 */
class RemoteBlocklist(
    private val file: File,
    private val url: String = HAGEZI_PRO,
    private val maxAgeMs: Long = MAX_AGE_MS,
    private val client: OkHttpClient = defaultClient
) {
    /** La copia guardada, o null si nunca se bajó. */
    fun cached(): File? = file.takeIf { it.isFile && it.length() > 0 }

    fun updatedAt(): Long? = cached()?.lastModified()

    fun isStale(now: Long = System.currentTimeMillis()): Boolean =
        updatedAt()?.let { now - it > maxAgeMs } ?: true

    /** Baja la lista. Si falla o viene algo raro, la copia anterior queda intacta. */
    @Throws(IOException::class)
    fun download(): Int {
        val tmp = File(file.parentFile, file.name + ".tmp")
        file.parentFile?.mkdirs()
        client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} bajando la lista de bloqueo")
            val body = resp.body ?: throw IOException("Respuesta vacía")
            tmp.outputStream().use { out -> body.byteStream().copyTo(out) }
        }
        val count = BlocklistParser.parseFile(tmp).size
        if (count < MIN_DOMAINS) {
            tmp.delete()
            throw IOException("La lista bajada tiene solo $count dominios")
        }
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) throw IOException("No se pudo guardar la lista")
        }
        return count
    }

    companion object {
        const val HAGEZI_PRO = "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/wildcard/pro-onlydomains.txt"
        const val MAX_AGE_MS = 7 * 24 * 60 * 60 * 1000L
        /** Una lista "válida" con menos que esto es una página de error o un archivo cortado. */
        const val MIN_DOMAINS = 1_000

        private val defaultClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}
