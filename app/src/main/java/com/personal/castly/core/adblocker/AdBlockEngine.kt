package com.personal.castly.core.adblocker

import com.personal.castly.BuildConfig
import com.personal.castly.data.settings.AppSettings
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Arrays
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
 * Se bloquea el dominio listado y todos sus subdominios. En igualdad de especificidad gana la
 * whitelist; si un subdominio está bloqueado por separado (adservice.google.com frente a
 * google.com), sigue bloqueándose por ser más específico.
 */
object AdBlockEngine {

    private const val TAG = "AdBlockEngine"
    private val BUNDLED = listOf("blocklists/ad_networks.txt", "blocklists/custom_blocklist.txt")

    @Volatile
    private var blockedHosts: SortedDomainSet = SortedDomainSet.EMPTY

    @Volatile
    private var isInitialized = false

    private val refreshMutex = Mutex()
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobLock = Any()
    private var activeRefreshJob: Deferred<Boolean>? = null
    private val _status = MutableStateFlow(AdBlockStatus())
    val status: StateFlow<AdBlockStatus> = _status.asStateFlow()

    @Volatile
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

    /** Carga la base y la copia guardada de la lista grande; si está vieja y activa, la renueva. */
    suspend fun initialize(context: Context) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val list = remote ?: RemoteBlocklist(File(appContext.filesDir, "adblock/hagezi-pro.txt")).also { remote = it }
        var needsRefresh = false
        refreshMutex.withLock {
            if (isInitialized) return@withLock
            reload(appContext)
            needsRefresh = AppSettings.adBlockEnabled.value && list.isStale()
        }
        if (needsRefresh) refresh(appContext)
    }

    /** Renueva la lista solo si falta copia local o está vencida. */
    suspend fun refreshIfStale(context: Context): Boolean = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val list = remote ?: RemoteBlocklist(File(appContext.filesDir, "adblock/hagezi-pro.txt")).also { remote = it }
        if (list.isStale()) refresh(appContext) else true
    }

    /** Lanza renovación en el scope de aplicación si falta o venció la copia local (sobrevive a cambios de pestaña). */
    fun refreshIfStaleAsync(context: Context) {
        val appContext = context.applicationContext
        val list = remote ?: RemoteBlocklist(File(appContext.filesDir, "adblock/hagezi-pro.txt")).also { remote = it }
        if (list.isStale()) refreshAsync(appContext)
    }

    /** Deduplica descargas simultáneas y corre en el scope de aplicación para no cortarse al cambiar de pestaña. */
    fun refreshAsync(context: Context): Deferred<Boolean> {
        val appContext = context.applicationContext
        synchronized(jobLock) {
            activeRefreshJob?.takeIf { it.isActive }?.let { return it }
            val deferred = engineScope.async { refresh(appContext) }
            activeRefreshJob = deferred
            deferred.invokeOnCompletion {
                synchronized(jobLock) {
                    if (activeRefreshJob === deferred) activeRefreshJob = null
                }
            }
            return deferred
        }
    }

    /** Baja de nuevo la lista grande y la aplica. Devuelve false si no se pudo. */
    suspend fun refresh(context: Context): Boolean = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
            val appContext = context.applicationContext
            val list = remote ?: RemoteBlocklist(File(appContext.filesDir, "adblock/hagezi-pro.txt")).also { remote = it }
            _status.update { it.copy(updating = true) }
            try {
                val count = list.download()
                Log.i(TAG, "Lista HaGeZi Pro actualizada: $count dominios")
                reload(appContext)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo actualizar la lista de bloqueo: ${e.message}")
                false
            } finally {
                _status.update { it.copy(updating = false) }
            }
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
        val compact = SortedDomainSet.from(combined)
        blockedHosts = compact
        isInitialized = true
        _status.update { it.copy(domains = compact.size, listUpdatedAt = remote?.updatedAt()) }
        Log.d(TAG, "${compact.size} dominios bloqueados en ${System.currentTimeMillis() - start} ms")
    }

    /**
     * Si un host debe bloquearse. Corre en el hilo de red del WebView en cada pedido: recorre el
     * host y sus padres ("x.ads.example.com" -> "ads.example.com" -> "example.com").
     */
    fun isBlocked(host: String?): Boolean {
        val clean = host?.lowercase()?.trimEnd('.')
        if (clean.isNullOrEmpty() || !isInitialized) return false
        return isBlocked(clean, blockedHosts, whitelist)
    }

    internal fun isBlocked(host: String, blocked: Set<String>, allowed: Set<String>): Boolean =
        isBlockedLookup(host, blocked::contains, allowed)

    internal fun isBlocked(host: String, blocked: SortedDomainSet, allowed: Set<String>): Boolean =
        isBlockedLookup(host, blocked::contains, allowed)

    private fun isBlockedLookup(host: String, isBlockedHost: (String) -> Boolean, allowed: Set<String>): Boolean {
        var candidate = host.lowercase().trimEnd('.')
        while (candidate.contains('.')) {
            if (allowed.contains(candidate)) return false
            if (isBlockedHost(candidate)) return true
            candidate = candidate.substringAfter('.')
        }
        return false
    }

    /** Agrega un dominio a la whitelist en runtime (prevalece en O(1) sobre [blockedHosts]). */
    fun allowHost(host: String) {
        whitelist.add(host.lowercase().trimEnd('.'))
    }

    /** Arreglo ordenado inmutable para ~200k dominios sin el costo por nodo de un [HashSet]. */
    internal class SortedDomainSet private constructor(private val domains: Array<String>) {
        val size: Int get() = domains.size

        operator fun contains(domain: String): Boolean = Arrays.binarySearch(domains, domain) >= 0

        companion object {
            val EMPTY = SortedDomainSet(emptyArray())

            fun from(domains: Collection<String>): SortedDomainSet {
                if (domains.isEmpty()) return EMPTY
                val sorted = domains.toTypedArray()
                Arrays.sort(sorted)
                return SortedDomainSet(sorted)
            }
        }
    }
}
