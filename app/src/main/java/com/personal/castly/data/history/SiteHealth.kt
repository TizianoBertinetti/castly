package com.personal.castly.data.history

import android.content.Context
import java.io.File
import java.net.URI
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Cómo viene andando cada sitio, según los envíos hechos desde este celular: así se avisa cuando uno que
 * andaba deja de andar. Solo cuentan las fallas de la página, no las de la tele ni las del Wi-Fi.
 *
 * Un archivo de texto: una línea por sitio, campos separados por tabulador, el último usado primero.
 */
object SiteHealth {

    private const val FILE = "estado_de_sitios.txt"
    private const val MAX_SITES = 60
    /** Una falla suelta es un enlace vencido o un video borrado; tres seguidas ya es el sitio. */
    internal const val FAILS_TO_WARN = 3

    data class Site(val host: String, val worked: Int, val lastWorkedMs: Long, val failsInARow: Int) {
        /** Andaba y ahora falla siempre. */
        val broken: Boolean get() = worked > 0 && failsInARow >= FAILS_TO_WARN
    }

    private val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, "site-health-io").apply { isDaemon = true } }
    private var file: File? = null
    private var sites: List<Site> = emptyList()
    private var touched = false

    fun init(context: Context) = init(File(context.filesDir, FILE))

    internal fun init(target: File) {
        synchronized(this) { file = target; sites = emptyList(); touched = false }
        ioExecutor.execute {
            val decoded = decode(runCatching { target.takeIf { it.exists() }?.readText().orEmpty() }.getOrDefault(""))
            synchronized(this) { if (!touched) sites = decoded }
        }
    }

    /** Anota cómo salió un envío y devuelve cómo quedó el sitio; null si no salió de una página. */
    @Synchronized
    fun record(pageUrl: String?, worked: Boolean, nowMs: Long = System.currentTimeMillis()): Site? {
        val host = hostOf(pageUrl) ?: return null
        val old = sites.firstOrNull { it.host == host } ?: Site(host, 0, 0L, 0)
        val updated = if (worked) Site(host, old.worked + 1, nowMs, 0) else old.copy(failsInARow = old.failsInARow + 1)
        save(listOf(updated) + sites.filterNot { it.host == host })
        return updated
    }

    /** Los que más se usan, con los que dejaron de andar primero. */
    @Synchronized
    fun mostUsed(limit: Int): List<Site> =
        sites.filter { it.worked > 0 }.sortedByDescending { it.worked }.take(limit).sortedByDescending { it.broken }

    @Synchronized
    fun clear() = save(emptyList())

    private fun save(updated: List<Site>) {
        touched = true
        sites = updated.take(MAX_SITES)
        val target = file ?: return
        val payload = encode(sites)
        ioExecutor.execute { HistoryTsv.writeAtomically(target, payload) }
    }

    internal fun flushForTest() {
        ioExecutor.submit {}.get()
    }

    internal fun encode(sites: List<Site>): String =
        sites.joinToString("\n") { "${it.host}\t${it.worked}\t${it.lastWorkedMs}\t${it.failsInARow}" }

    internal fun decode(text: String): List<Site> = text.lines().mapNotNull { line ->
        val f = line.split('\t')
        if (f.size < 4 || f[0].isBlank()) return@mapNotNull null
        Site(f[0], f[1].toIntOrNull() ?: 0, f[2].toLongOrNull() ?: 0L, f[3].toIntOrNull() ?: 0)
    }.take(MAX_SITES)

    internal fun hostOf(pageUrl: String?): String? {
        val uri = runCatching { URI(pageUrl.orEmpty()) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https")) return null
        return uri.host?.lowercase(Locale.ROOT)?.removePrefix("www.")?.takeIf { it.isNotBlank() }
    }
}
