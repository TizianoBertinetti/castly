package com.personal.castly.core.adblocker

import com.personal.castly.BuildConfig
import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Estado del bloqueador para Ajustes. */
data class AdBlockStatus(
    val domains: Int = 0,
    /** Cuándo se bajó la lista grande, o null si todavía no hay copia. */
    val listUpdatedAt: Long? = null,
    val updating: Boolean = false
)

/**
 * Motor de bloqueo de anuncios por dominio.
 *
 * Listas:
 *   - assets/blocklists/ad_networks.txt y custom_blocklist.txt: base incluida con la app.
 *   - HaGeZi Pro ([RemoteBlocklist]): se baja y se guarda en el celular; se renueva cada semana.
 *
 * Se bloquea el dominio listado y todos sus subdominios. La whitelist gana solo si es más
 * específica que la entrada bloqueada (adservice.google.com se bloquea aunque google.com esté).
 */
object AdBlockEngine {

    private const val TAG = "AdBlockEngine"
    private val BUNDLED = listOf("blocklists/ad_networks.txt", "blocklists/custom_blocklist.txt")

    @Volatile
    private var blockedHosts: Set<String> = emptySet()

    @Volatile
    private var isInitialized = false

    private val _status = MutableStateFlow(AdBlockStatus())
    val status: StateFlow<AdBlockStatus> = _status.asStateFlow()

    private var remote: RemoteBlocklist? = null

    /** Dominios que nunca se bloquean (con sus subdominios): CDNs de video y sitios de contenido. */
    private val whitelist: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().apply {
        addAll(
            listOf(
                "jwplatform.com", "jwpcdn.com", "akamaized.net", "cloudfront.net", "fastly.net",
                // Google y Cloudflare: los usan players y desafíos anti-bot de muchos sitios
                "google.com", "googleapis.com", "gstatic.com", "recaptcha.net",
                "cloudflare.com", "cdnjs.cloudflare.com", "challenges.cloudflare.com",
                // Librerías de players
                "jsdelivr.net", "unpkg.com"
            )
        )
    }

    /** Carga la base y la copia guardada de la lista grande; si está vieja, la renueva. */
    suspend fun initialize(context: Context) = withContext(Dispatchers.IO) {
        if (isInitialized) return@withContext
        val list = RemoteBlocklist(File(context.filesDir, "adblock/hagezi-pro.txt"))
        remote = list
        reload(context)
        isInitialized = true
        if (list.isStale()) refresh(context)
    }

    /** Baja de nuevo la lista grande y la aplica. Devuelve false si no se pudo. */
    suspend fun refresh(context: Context): Boolean = withContext(Dispatchers.IO) {
        val list = remote ?: return@withContext false
        _status.value = _status.value.copy(updating = true)
        try {
            val count = list.download()
            Log.i(TAG, "Lista HaGeZi Pro actualizada: $count dominios")
            reload(context)
            true
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo actualizar la lista de bloqueo: ${e.message}")
            false
        } finally {
            _status.value = _status.value.copy(updating = false)
        }
    }

    private fun reload(context: Context) {
        val start = System.currentTimeMillis()
        val combined = HashSet<String>(250_000)
        BUNDLED.forEach { BlocklistParser.parseFromAssets(context, it, combined) }
        remote?.cached()?.let { file ->
            runCatching { BlocklistParser.parseFile(file, combined) }
                .onFailure { Log.e(TAG, "Copia de la lista dañada: ${it.message}") }
        }
        blockedHosts = combined
        _status.value = _status.value.copy(domains = combined.size, listUpdatedAt = remote?.updatedAt())
        Log.d(TAG, "${combined.size} dominios bloqueados en ${System.currentTimeMillis() - start} ms")
    }

    /**
     * Si un host debe bloquearse. Corre en el hilo de red del WebView en cada pedido: recorre el
     * host y sus padres ("x.ads.example.com" -> "ads.example.com" -> "example.com").
     */
    fun isBlocked(host: String?): Boolean {
        if (host.isNullOrEmpty() || !isInitialized) return false
        return isBlocked(host.lowercase(), blockedHosts, whitelist)
    }

    internal fun isBlocked(host: String, blocked: Set<String>, allowed: Set<String>): Boolean {
        var candidate = host
        while (candidate.contains('.')) {
            if (blocked.contains(candidate)) return true
            if (allowed.contains(candidate)) return false
            candidate = candidate.substringAfter('.')
        }
        return false
    }

    /** Agrega un dominio a la whitelist en runtime. */
    fun allowHost(host: String) {
        val normalized = host.lowercase()
        whitelist.add(normalized)
        blockedHosts = blockedHosts - normalized
    }
}
