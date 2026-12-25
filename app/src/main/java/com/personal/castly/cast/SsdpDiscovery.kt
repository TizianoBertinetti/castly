package com.personal.castly.cast

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Busca TVs en el Wi-Fi por SSDP (UPnP).
 *
 * Un TV moderno anuncia varios dispositivos UPnP con el MISMO nombre: una Samsung publica el
 * MediaRenderer (el que reproduce video) y además RemoteControlReceiver, MainTVServer2 y DIAL.
 * Solo se listan los que tienen el servicio AVTransport; si no, el usuario ve el TV repetido
 * y la mitad de las entradas no funcionan.
 */
object SsdpDiscovery {

    private const val TAG = "SsdpDiscovery"

    private const val SSDP_ADDRESS = "239.255.255.250"
    private const val SSDP_PORT = 1900
    /** Los TVs contestan dentro de MX segundos; se escucha un poco más por si el Wi-Fi está lento. */
    private const val MX = 2
    private const val LISTEN_MS = 3500L
    private const val SEARCH_ROUNDS = 3
    private const val SEARCH_INTERVAL_MS = 400L
    private const val DESCRIPTION_TIMEOUT_MS = 3000
    private const val MAX_DESCRIPTION_BYTES = 512 * 1024
    private const val NOT_RENDERER_TTL_MS = 5 * 60_000L
    private const val UDP_BUFFER_SIZE = 8192

    private val SEARCH_TARGETS = listOf(
        "urn:schemas-upnp-org:device:MediaRenderer:1",
        "urn:schemas-upnp-org:service:AVTransport:1",
        // Algunos TVs solo contestan a ssdp:all; lo que no es un renderer se descarta por la descripción
        "ssdp:all"
    )

    private val devices = ConcurrentHashMap<String, DiscoveredDevice>()
    /** Descripciones sin AVTransport (routers, NAS, la parte "control remoto" del TV), con TTL. */
    private val notRenderers = ConcurrentHashMap<String, Long>()

    fun getDevice(id: String): DiscoveredDevice? = devices[id]

    /**
     * Busca TVs durante unos segundos. [onUpdate] recibe la lista cada vez que aparece uno nuevo,
     * así la UI no espera a que termine la búsqueda. [knownLocations] son descripciones de TVs ya
     * usados: se piden directo, porque muchos routers (mesh, IGMP snooping) pierden el multicast.
     */
    suspend fun search(
        context: Context,
        knownLocations: Collection<String> = emptyList(),
        onUpdate: (List<DiscoveredDevice>) -> Unit = {}
    ): List<DiscoveredDevice> = withContext(Dispatchers.IO) {
        notRenderers.clear()
        val found = ConcurrentHashMap<String, DiscoveredDevice>()
        val seenLocations = ConcurrentHashMap.newKeySet<String>()

        fun offer(location: String, senderIp: String?) {
            if (!location.startsWith("http", ignoreCase = true) || !seenLocations.add(location)) return
            // Lo anuncia cualquiera de la red: solo se pide a equipos de la casa
            if (senderIp != null && !isLocal(location)) return
            launch {
                val device = describe(location, senderIp) ?: return@launch
                if (found.putIfAbsent(device.id, device) == null) onUpdate(sorted(found.values))
            }
        }

        knownLocations.forEach { offer(it, null) }

        var multicastLock: WifiManager.MulticastLock? = null
        var searchSocket: MulticastSocket? = null
        var notifySocket: MulticastSocket? = null
        try {
            multicastLock = acquireMulticastLock(context)
            searchSocket = try {
                openSearchSocket()
            } catch (e: IOException) {
                Log.e(TAG, "No se pudo abrir el socket SSDP (¿sin Wi-Fi?): ${e.message}")
                null
            }
            notifySocket = openNotifySocket()
            val deadline = System.currentTimeMillis() + LISTEN_MS
            val listeners = listOfNotNull(searchSocket, notifySocket).map { socket ->
                launch { receiveUntil(socket, deadline) { message, sender -> parseAnnouncement(message)?.let { offer(it, sender) } } }
            }
            val activeSearch = searchSocket
            if (activeSearch != null) {
                repeat(SEARCH_ROUNDS) {
                    sendSearch(activeSearch)
                    delay(SEARCH_INTERVAL_MS)
                }
            }
            listeners.joinAll()
        } finally {
            searchSocket?.close()
            notifySocket?.close()
            if (multicastLock?.isHeld == true) multicastLock.release()
        }
        found
    }.let { found ->
        // withContext volvió recién cuando terminaron de bajar las descripciones (cada una con su timeout)
        sorted(found.values)
    }

    private fun sorted(list: Collection<DiscoveredDevice>) = list.sortedBy { it.friendlyName.lowercase() }

    /** Socket para mandar M-SEARCH y recibir las respuestas unicast de los TVs. */
    private fun openSearchSocket(): MulticastSocket {
        val socket = MulticastSocket(null as SocketAddress?)
        try {
            LanNetwork.bind(socket)
            socket.bind(InetSocketAddress(0))
            LanNetwork.networkInterface()?.let { runCatching { socket.networkInterface = it } }
            socket.timeToLive = 4
            return socket
        } catch (e: IOException) {
            socket.close()
            throw e
        }
    }

    /**
     * Escucha los NOTIFY que los TVs mandan solos. Es opcional: si otra app tiene el puerto 1900
     * sin compartirlo, la búsqueda sigue solo con M-SEARCH.
     */
    private fun openNotifySocket(): MulticastSocket? {
        val socket = MulticastSocket(null as SocketAddress?)
        return try {
            socket.reuseAddress = true
            LanNetwork.bind(socket)
            socket.bind(InetSocketAddress(SSDP_PORT))
            socket.joinGroup(InetSocketAddress(InetAddress.getByName(SSDP_ADDRESS), SSDP_PORT), LanNetwork.networkInterface())
            socket
        } catch (e: IOException) {
            Log.w(TAG, "Sin escucha de NOTIFY (${e.message}); se busca solo con M-SEARCH")
            socket.close()
            null
        }
    }

    private fun sendSearch(socket: MulticastSocket) {
        val group = InetAddress.getByName(SSDP_ADDRESS)
        for (target in SEARCH_TARGETS) {
            val message = "M-SEARCH * HTTP/1.1\r\n" +
                "HOST: $SSDP_ADDRESS:$SSDP_PORT\r\n" +
                "MAN: \"ssdp:discover\"\r\n" +
                "MX: $MX\r\n" +
                "ST: $target\r\n" +
                "USER-AGENT: ${DlnaController.USER_AGENT}\r\n" +
                "\r\n"
            val bytes = message.toByteArray(Charsets.UTF_8)
            try {
                socket.send(DatagramPacket(bytes, bytes.size, group, SSDP_PORT))
            } catch (e: IOException) {
                Log.w(TAG, "No se pudo mandar M-SEARCH: ${e.message}")
            }
        }
    }

    /** Lee mensajes hasta [deadline] (no hasta que haya silencio: en una red con muchos equipos nunca lo hay). */
    private fun receiveUntil(socket: DatagramSocket, deadline: Long, onMessage: (String, String?) -> Unit) {
        val buffer = ByteArray(UDP_BUFFER_SIZE)
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.soTimeout = remaining.toInt()
                socket.receive(packet)
            } catch (e: SocketTimeoutException) {
                return
            } catch (e: IOException) {
                return
            }
            onMessage(String(packet.data, 0, packet.length, Charsets.UTF_8), packet.address?.hostAddress)
        }
    }

    /** LOCATION de una respuesta a M-SEARCH o de un NOTIFY ssdp:alive; null si no corresponde. */
    internal fun parseAnnouncement(message: String): String? {
        val firstLine = message.lineSequence().firstOrNull()?.trim().orEmpty()
        val isResponse = Regex("""^HTTP/1\.[01]\s+200\b""", RegexOption.IGNORE_CASE).containsMatchIn(firstLine)
        val isAlive = firstLine.startsWith("NOTIFY", ignoreCase = true) &&
            header(message, "NTS")?.equals("ssdp:alive", ignoreCase = true) == true
        if (!isResponse && !isAlive) return null
        return header(message, "LOCATION")
    }

    private fun header(message: String, name: String): String? =
        Regex("^$name\\s*:\\s*(.*?)\\s*$", setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE))
            .find(message)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }

    private fun isLocal(location: String): Boolean =
        runCatching { URL(location).host }.getOrNull()?.let(CastV2Protocol::isLocalCastHost) == true

    /** Una descripción pesa pocos KB: con tope, para que un equipo de la red no llene la memoria. */
    internal fun readDescription(input: InputStream): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return out.toString("UTF-8")
            out.write(buffer, 0, read)
            if (out.size() > MAX_DESCRIPTION_BYTES) throw IOException("descripción demasiado grande")
        }
    }

    /** Baja y lee la descripción; null si no es un renderer o no contestó. */
    fun describe(location: String, senderIp: String?): DiscoveredDevice? {
        val negativeUntil = notRenderers[location]
        if (negativeUntil != null) {
            if (negativeUntil > System.currentTimeMillis()) return null
            notRenderers.remove(location, negativeUntil)
        }
        var server = ""
        val xml = try {
            val connection = LanNetwork.openConnection(location).apply {
                connectTimeout = DESCRIPTION_TIMEOUT_MS
                readTimeout = DESCRIPTION_TIMEOUT_MS
                setRequestProperty("User-Agent", DlnaController.USER_AGENT)
                setRequestProperty("Connection", "close")
            }
            try {
                if (connection.responseCode != 200) return null
                server = connection.getHeaderField("Server").orEmpty()
                connection.inputStream.use(::readDescription)
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
            Log.d(TAG, "Sin descripción en $location: ${e.message}")
            return null
        }
        val address = senderIp ?: runCatching { URL(location).host }.getOrNull().orEmpty()
        val device = parseDeviceDescription(xml, location, address, server)
        if (device == null) {
            notRenderers[location] = System.currentTimeMillis() + NOT_RENDERER_TTL_MS
        } else {
            devices[device.id] = device
        }
        return device
    }

    /**
     * null si la descripción no tiene AVTransport (no es un dispositivo al que se le pueda mandar video).
     * @param server header Server con que el TV entregó la descripción (identifica su software DLNA).
     */
    fun parseDeviceDescription(xml: String, locationUrl: String, senderIp: String, server: String = ""): DiscoveredDevice? {
        val base = xmlValue(xml, "URLBase") ?: locationUrl
        val services = Regex("""<(?:\w+:)?service\b[^>]*>(.*?)</(?:\w+:)?service>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            .findAll(xml)
            .map { it.groupValues[1] }
            .toList()
        // Bloque por bloque: una sola regex desde el primer <service> abarcaba varios servicios y en
        // Samsung (RenderingControl antes que AVTransport) devolvía el controlURL equivocado.
        // S-8: un equipo de la red no puede hacer que la app mande SOAP a otro host: el control tiene que
        // estar en el mismo equipo que entregó la descripción
        val ownHost = runCatching { URL(locationUrl).host }.getOrNull().orEmpty()
        fun sameDevice(url: String): Boolean = runCatching { URL(url).host }.getOrNull()
            ?.let { it.equals(ownHost, ignoreCase = true) || it == senderIp } == true
        fun controlUrl(type: String): String? = services
            .firstOrNull { xmlValue(it, "serviceType")?.contains(":service:$type:", ignoreCase = true) == true }
            ?.let { xmlValue(it, "controlURL") }
            ?.let { resolveControlUrl(base, it) }
            ?.takeIf { sameDevice(it) }

        val avTransport = controlUrl("AVTransport") ?: return null
        return DiscoveredDevice(
            id = xmlValue(xml, "UDN") ?: locationUrl,
            friendlyName = xmlValue(xml, "friendlyName") ?: "TV ($senderIp)",
            manufacturer = xmlValue(xml, "manufacturer").orEmpty(),
            modelName = xmlValue(xml, "modelName").orEmpty(),
            modelNumber = xmlValue(xml, "modelNumber").orEmpty(),
            server = server,
            address = senderIp,
            locationUrl = locationUrl,
            avTransportControlUrl = avTransport,
            renderingControlUrl = controlUrl("RenderingControl").orEmpty(),
            connectionManagerControlUrl = controlUrl("ConnectionManager").orEmpty()
        )
    }

    fun resolveControlUrl(locationUrl: String, controlUrl: String): String {
        if (controlUrl.isBlank()) return locationUrl
        val trimmed = controlUrl.trim()
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            return trimmed
        }
        return try {
            // Resolución RFC: rutas relativas sin "/" inicial se resuelven contra la carpeta del descriptor
            URL(URL(locationUrl), trimmed).toString()
        } catch (e: Exception) {
            trimmed
        }
    }

    private fun xmlValue(xml: String, tagName: String): String? {
        val escaped = Regex.escape(tagName)
        val match = Regex(
            """<(?:\w+:)?$escaped(?:\s+(?:[^/>]|/(?!>))*)?>(.*?)</(?:\w+:)?$escaped\s*>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        ).find(xml) ?: return null
        return DlnaController.unescapeXml(match.groupValues[1]).trim().takeIf { it.isNotBlank() }
    }

    private fun acquireMulticastLock(context: Context): WifiManager.MulticastLock {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        return wifiManager.createMulticastLock("castly_ssdp_discovery").also {
            it.setReferenceCounted(true)
            it.acquire()
        }
    }
}

data class DiscoveredDevice(
    val id: String,
    val friendlyName: String,
    val manufacturer: String,
    val modelName: String,
    val address: String,
    val locationUrl: String,
    val avTransportControlUrl: String,
    val renderingControlUrl: String,
    /** Para preguntarle al TV qué formatos acepta (GetProtocolInfo). Vacío si no lo expone. */
    val connectionManagerControlUrl: String = "",
    val modelNumber: String = "",
    /** Header Server de la descripción: el software DLNA del TV (para el informe de un cast). */
    val server: String = "",
    /** Equipo Google Cast que además expone el control remoto de Android TV / Google TV (puerto 6466). */
    val androidTvRemote: Boolean = false
)
