package com.personal.castly.cast

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import kotlin.coroutines.resume

/**
 * Descubre dispositivos **Google Cast / Chromecast** en la red local usando DNS-SD (`_googlecast._tcp`)
 * mediante [NsdManager] nativo de Android (sin Google Play Services ni dependencias externas) y
 * consulta directa TCP a equipos ya conocidos (`cast://`).
 */
object ChromecastDiscovery {

    private const val TAG = "ChromecastDiscovery"
    private const val SERVICE_TYPE = "_googlecast._tcp."
    private const val CAPABILITY_VIDEO_OUT = 0x01
    private const val RESOLVE_TIMEOUT_MS = 1_500L
    private const val DEFAULT_LISTEN_MS = 3_500L
    private const val PROBE_TIMEOUT_MS = 1_200

    private val devices = ConcurrentHashMap<String, DiscoveredDevice>()
    private val resolveMutex = Mutex()
    private val directExecutor = Executor { runnable -> runnable.run() }

    fun getDevice(id: String): DiscoveredDevice? = devices[id]

    /**
     * Construye un [DiscoveredDevice] a partir del registro TXT de `_googlecast._tcp`. Devuelve null
     * si el dispositivo solo soporta audio (p. ej. parlantes Google Home/Nest sin salida de video) o
     * si su host/puerto no pertenecen a la red local.
     */
    internal fun parseTxtAttributes(
        attributes: Map<String, ByteArray?>,
        host: String,
        port: Int,
        serviceName: String
    ): DiscoveredDevice? {
        if (!CastV2Protocol.isLocalCastHost(host) || port !in 1..65535) return null
        fun attr(key: String): String? =
            attributes[key]?.let { String(it, Charsets.UTF_8).trim() }?.takeIf { it.isNotEmpty() }

        val capabilities = attr("ca")?.toIntOrNull()
        if (capabilities != null && (capabilities and CAPABILITY_VIDEO_OUT) == 0) {
            return null
        }

        val castId = attr("id") ?: serviceName.trim().takeIf { it.isNotEmpty() } ?: "$host:$port"
        val model = attr("md") ?: "Chromecast"
        val friendlyName = attr("fn") ?: attr("md") ?: serviceName.trim().takeIf { it.isNotEmpty() } ?: "Chromecast ($host)"
        val device = DiscoveredDevice(
            id = "${CastV2Protocol.CAST_DEVICE_ID_PREFIX}$castId",
            friendlyName = friendlyName,
            manufacturer = "Google Cast",
            modelName = model,
            address = host,
            locationUrl = CastV2Protocol.buildLocationUrl(host, port, castId, friendlyName, model),
            avTransportControlUrl = "",
            renderingControlUrl = "",
            connectionManagerControlUrl = "",
            server = "Google Cast ($model)"
        )
        return device
    }

    /** Verifica por TCP si un Chromecast ya recordado (`cast://host:port?...`) responde ahora en la LAN. */
    fun probeKnown(locationUrl: String, timeoutMs: Int = PROBE_TIMEOUT_MS): DiscoveredDevice? {
        val endpoint = CastV2Protocol.parseLocationUrl(locationUrl) ?: return null
        val reachable = runCatching {
            Socket().use { s ->
                s.connect(InetSocketAddress(endpoint.host, endpoint.port), timeoutMs)
            }
            true
        }.getOrDefault(false)
        if (!reachable) return null

        val model = endpoint.modelName.ifBlank { "Chromecast" }
        val device = DiscoveredDevice(
            id = "${CastV2Protocol.CAST_DEVICE_ID_PREFIX}${endpoint.deviceId}",
            friendlyName = endpoint.friendlyName,
            manufacturer = "Google Cast",
            modelName = model,
            address = endpoint.host,
            locationUrl = CastV2Protocol.buildLocationUrl(
                endpoint.host, endpoint.port, endpoint.deviceId, endpoint.friendlyName, model
            ),
            avTransportControlUrl = "",
            renderingControlUrl = "",
            connectionManagerControlUrl = "",
            server = "Google Cast ($model)",
            // Esta prueba no mira si es Google TV: se conserva lo que ya se sabía
            androidTvRemote = devices["${CastV2Protocol.CAST_DEVICE_ID_PREFIX}${endpoint.deviceId}"]?.androidTvRemote == true
        )
        devices[device.id] = device
        return device
    }

    suspend fun search(
        context: Context,
        knownLocations: Collection<String> = emptyList(),
        listenMs: Long = DEFAULT_LISTEN_MS,
        onUpdate: (List<DiscoveredDevice>) -> Unit = {}
    ): List<DiscoveredDevice> = withContext(Dispatchers.IO) {
        val found = ConcurrentHashMap<String, DiscoveredDevice>()
        val seenServices = ConcurrentHashMap.newKeySet<String>()
        val activeCleanups = ConcurrentHashMap.newKeySet<() -> Unit>()
        val tvProbes = java.util.concurrent.ConcurrentLinkedQueue<kotlinx.coroutines.Job>()

        fun registerDevice(resolved: DiscoveredDevice) {
            // La respuesta por mDNS no sabe si es Google TV: no tiene que borrar lo que ya se averiguó
            val device = resolved.copy(androidTvRemote = resolved.androidTvRemote || devices[resolved.id]?.androidTvRemote == true)
            devices[device.id] = device
            if (found.putIfAbsent(device.id, device) == null) {
                onUpdate(sorted(found.values))
                // Un Google TV / Android TV también atiende el control remoto en el 6466: se lo marca
                // para mostrarlo como "Google TV" y ofrecer el control de la tele.
                tvProbes += launch {
                    if (!device.androidTvRemote && AndroidTvTls.isReachable(device.address)) {
                        val tv = device.copy(androidTvRemote = true)
                        devices[tv.id] = tv
                        found[tv.id] = tv
                        onUpdate(sorted(found.values))
                    }
                }
            }
        }

        for (loc in knownLocations) {
            if (!CastV2Protocol.isLocalCastHost(CastV2Protocol.parseLocationUrl(loc)?.host.orEmpty())) continue
            launch {
                probeKnown(loc)?.let(::registerDevice)
            }
        }

        val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (nsd == null) {
            delay(400L)
            tvProbes.forEach { it.join() }
            return@withContext sorted(found.values)
        }

        val multicastLock = acquireMulticastLock(context)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "Falló inicio de búsqueda NSD ($errorCode)")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!seenServices.add(serviceInfo.serviceName)) return
                launch {
                    val resolved = resolveServiceInfo(nsd, serviceInfo, activeCleanups)
                        ?: resolveServiceInfo(nsd, serviceInfo, activeCleanups) // recién despierta suele fallar la primera
                        ?: return@launch
                    registerDevice(resolved)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
        }

        val started = runCatching {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            true
        }.getOrElse { e ->
            Log.w(TAG, "No se pudo iniciar NsdManager: ${e.message}")
            false
        }

        try {
            if (started) delay(listenMs) else delay(400L)
        } finally {
            activeCleanups.forEach { cleanup -> runCatching { cleanup() } }
            activeCleanups.clear()
            if (started) runCatching { nsd.stopServiceDiscovery(listener) }
            if (multicastLock?.isHeld == true) runCatching { multicastLock.release() }
        }
        tvProbes.forEach { it.join() }
        sorted(found.values)
    }

    private suspend fun resolveServiceInfo(
        nsd: NsdManager,
        serviceInfo: NsdServiceInfo,
        activeCleanups: MutableSet<() -> Unit>
    ): DiscoveredDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        resolveApi34(nsd, serviceInfo, activeCleanups)
    } else {
        resolveLegacy(nsd, serviceInfo)
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private suspend fun resolveApi34(
        nsd: NsdManager,
        serviceInfo: NsdServiceInfo,
        activeCleanups: MutableSet<() -> Unit>
    ): DiscoveredDevice? {
        val deferred = CompletableDeferred<DiscoveredDevice?>()
        lateinit var callback: NsdManager.ServiceInfoCallback
        val unregister = { runCatching { nsd.unregisterServiceInfoCallback(callback) }; Unit }
        callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                deferred.complete(null)
            }

            override fun onServiceUpdated(updated: NsdServiceInfo) {
                val host = pickLocalAddress(updated.hostAddresses) ?: return
                val parsed = parseTxtAttributes(updated.attributes, host, updated.port, updated.serviceName)
                deferred.complete(parsed)
                unregister()
            }

            override fun onServiceLost() {
                deferred.complete(null)
            }

            override fun onServiceInfoCallbackUnregistered() = Unit
        }
        activeCleanups.add(unregister)
        runCatching {
            nsd.registerServiceInfoCallback(serviceInfo, directExecutor, callback)
        }.onFailure {
            activeCleanups.remove(unregister)
            return null
        }
        return try {
            withTimeoutOrNull(RESOLVE_TIMEOUT_MS) { deferred.await() }
        } finally {
            activeCleanups.remove(unregister)
            unregister()
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun resolveLegacy(nsd: NsdManager, serviceInfo: NsdServiceInfo): DiscoveredDevice? =
        resolveMutex.withLock {
            withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
                suspendCancellableCoroutine { cont ->
                    nsd.resolveService(
                        serviceInfo,
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                                if (cont.isActive) cont.resume(null)
                            }

                            override fun onServiceResolved(resolved: NsdServiceInfo) {
                                val host = resolved.host?.hostAddress?.takeIf(CastV2Protocol::isLocalCastHost)
                                val parsed = if (host != null) {
                                    parseTxtAttributes(resolved.attributes, host, resolved.port, resolved.serviceName)
                                } else {
                                    null
                                }
                                if (cont.isActive) cont.resume(parsed)
                            }
                        }
                    )
                }
            }
        }

    private fun pickLocalAddress(addresses: List<InetAddress>): String? {
        val v4 = addresses.firstNotNullOfOrNull { addr ->
            (addr as? Inet4Address)?.hostAddress?.takeIf(CastV2Protocol::isLocalCastHost)
        }
        if (v4 != null) return v4
        return addresses.firstNotNullOfOrNull { addr ->
            addr.hostAddress?.substringBefore('%')?.takeIf(CastV2Protocol::isLocalCastHost)
        }
    }

    private fun sorted(list: Collection<DiscoveredDevice>) =
        list.sortedBy { it.friendlyName.lowercase() }

    private fun acquireMulticastLock(context: Context): WifiManager.MulticastLock? = runCatching {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wm.createMulticastLock("castly_cast_discovery").apply {
            setReferenceCounted(true)
            acquire()
        }
    }.getOrNull()
}
