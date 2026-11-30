package com.personal.castly.core.adblocker

import com.personal.castly.core.stream.UpstreamClient
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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
    private val client: OkHttpClient = defaultClient,
    private val maxDownloadBytes: Long = MAX_DOWNLOAD_BYTES
) {
    /** La copia guardada, o null si nunca se bajó. */
    fun cached(): File? = file.takeIf { it.isFile && it.length() > 0 }

    fun updatedAt(): Long? = cached()?.lastModified()

    fun isStale(now: Long = System.currentTimeMillis()): Boolean =
        updatedAt()?.let { now - it > maxAgeMs } ?: true

    /** Baja la lista. Si falla o viene algo raro, la copia anterior queda intacta. */
    @Throws(IOException::class)
    fun download(): Int {
        val dir = file.parentFile
        dir?.mkdirs()
        val tmp = File.createTempFile("${file.name}.", ".tmp", dir)
        try {
            client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} bajando la lista de bloqueo")
                val body = resp.body ?: throw IOException("Respuesta vacía")
                val declared = body.contentLength()
                if (declared > maxDownloadBytes) {
                    throw IOException("La lista de bloqueo supera el máximo de $maxDownloadBytes bytes ($declared)")
                }
                tmp.outputStream().use { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(32 * 1024)
                        var total = 0L
                        while (true) {
                            val read = input.read(buf)
                            if (read < 0) break
                            total += read
                            if (total > maxDownloadBytes) {
                                throw IOException("La lista de bloqueo supera el máximo de $maxDownloadBytes bytes")
                            }
                            out.write(buf, 0, read)
                        }
                    }
                }
            }
            val count = BlocklistParser.parseFile(tmp).size
            if (count < MIN_DOMAINS) {
                throw IOException("La lista bajada tiene solo $count dominios")
            }
            moveAtomically(tmp, file)
            return count
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
    }

    private fun moveAtomically(src: File, dst: File) {
        val srcPath = src.toPath()
        val dstPath = dst.toPath()
        try {
            Files.move(srcPath, dstPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(srcPath, dstPath, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        const val HAGEZI_PRO = "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/wildcard/pro-onlydomains.txt"
        const val MAX_AGE_MS = 7 * 24 * 60 * 60 * 1000L
        /** Tope duro de descarga (16 MiB) para evitar desbordar disco o RAM si el origen cambia. */
        const val MAX_DOWNLOAD_BYTES = 16L * 1024L * 1024L
        /** Una lista "válida" con menos que esto es una página de error o un archivo cortado. */
        const val MIN_DOMAINS = 1_000

        private val defaultClient: OkHttpClient by lazy {
            UpstreamClient.sharedOkHttpClient().newBuilder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .build()
        }
    }
}
