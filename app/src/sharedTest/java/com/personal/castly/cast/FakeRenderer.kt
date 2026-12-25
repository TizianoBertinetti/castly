package com.personal.castly.cast

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * TV DLNA mínimo para tests: contesta SOAP en /avt, /rc y /cm con comportamientos configurables
 * (tipos que rechaza con 714, Play ocupado con 701, estados de carga) y registra lo que recibió.
 */
class FakeRenderer(address: InetAddress = InetAddress.getLoopbackAddress()) : AutoCloseable {

    data class Call(val path: String, val action: String, val body: String, val atMs: Long = System.currentTimeMillis(), val soapAction: String = "")

    /** Tipos MIME que el TV rechaza en SetAVTransportURI (714). */
    @Volatile var rejectedMimeTypes: Set<String> = emptySet()
    /** Cuántos Play contesta 701 antes de aceptar. */
    val busyPlays = AtomicInteger(0)
    /** Cuántos GetTransportInfo contesta TRANSITIONING después de SetAVTransportURI. */
    val loadingPolls = AtomicInteger(0)
    /** TVs que empiezan a reproducir solos apenas reciben SetAVTransportURI (sin esperar Play). */
    @Volatile var autoPlayOnSetUri: Boolean = false
    @Volatile var sink = "http-get:*:video/mp4:*,http-get:*:video/mpeg:*"
    @Volatile var state = "NO_MEDIA_PRESENT"
    @Volatile var status = "OK"
    /** La URI del último SetAVTransportURI. */
    @Volatile var uri = ""
    /**
     * Lo que hace el TV con el video al recibir Play (en otro hilo, arrancando en TRANSITIONING):
     * pedirlo, leer un poco y cambiar [state]/[status] como un TV de verdad. null = pasa a PLAYING sin pedirlo.
     */
    @Volatile var onPlay: ((uri: String) -> Unit)? = null

    val calls = CopyOnWriteArrayList<Call>()
    fun actions() = calls.map { it.action }

    private val server = ServerSocket(0, 50, address)
    val baseUrl = "http://${address.hostAddress}:${server.localPort}"

    val device = DiscoveredDevice(
        id = "uuid:fake-tv-${server.localPort}", // DlnaController recuerda datos por TV: uno distinto por test
        friendlyName = "[TV] Falso",
        manufacturer = "Castly",
        modelName = "Test",
        address = address.hostAddress!!,
        locationUrl = "$baseUrl/dmr",
        avTransportControlUrl = "$baseUrl/avt",
        renderingControlUrl = "$baseUrl/rc",
        connectionManagerControlUrl = "$baseUrl/cm"
    )

    init {
        thread(isDaemon = true, name = "fake-renderer") {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { handle(socket) }
            }
        }
    }

    private fun handle(socket: Socket) = socket.use { s ->
        val input = s.getInputStream()
        val path = readLine(input).split(' ').getOrElse(1) { "/" }
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readLine(input)
            if (line.isEmpty()) break
            headers[line.substringBefore(':').trim().lowercase()] = line.substringAfter(':').trim()
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        val body = String(ByteArray(length).also { DataInputStream(input).readFully(it) }, Charsets.UTF_8)
        val action = headers["soapaction"].orEmpty().trim('"').substringAfter('#')
        calls += Call(path, action, body, soapAction = headers["soapaction"].orEmpty())

        val (status, payload) = if (path == "/dmr") 200 to description() else if (path !in setOf("/avt", "/rc", "/cm")) 404 to "" else respond(action, body)
        val bytes = payload.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $status X${CRLF}Content-Type: text/xml; charset=\"utf-8\"${CRLF}" +
            "Content-Length: ${bytes.size}${CRLF}Connection: close$CRLF$CRLF"
        runCatching { s.getOutputStream().apply { write(head.toByteArray()); write(bytes); flush() } }
    }

    private fun description() = """<?xml version="1.0"?><root xmlns="urn:schemas-upnp-org:device-1-0"><device>
        <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType><friendlyName>${device.friendlyName}</friendlyName>
        <manufacturer>Castly</manufacturer><modelName>Test</modelName><UDN>${device.id}</UDN><serviceList>""" +
        listOf("AVTransport" to "avt", "RenderingControl" to "rc", "ConnectionManager" to "cm").joinToString("") { (name, path) ->
            "<service><serviceType>urn:schemas-upnp-org:service:$name:1</serviceType><serviceId>urn:upnp-org:serviceId:$name</serviceId>" +
                "<controlURL>/$path</controlURL><eventSubURL>/$path/event</eventSubURL><SCPDURL>/$path/scpd</SCPDURL></service>"
        } + "</serviceList></device></root>"

    private fun respond(action: String, body: String): Pair<Int, String> = when (action) {
        "SetAVTransportURI" -> {
            val mime = Regex("""protocolInfo=&quot;http-get:\*:([^:]+):""").find(body)?.groupValues?.get(1)
            if (mime in rejectedMimeTypes) fault(714) else {
                uri = Regex("<CurrentURI>(.*?)</CurrentURI>").find(body)?.groupValues?.get(1).orEmpty().replace("&amp;", "&")
                state = when {
                    loadingPolls.get() > 0 -> "TRANSITIONING"
                    autoPlayOnSetUri -> "PLAYING"
                    else -> "STOPPED"
                }
                ok(action)
            }
        }
        "GetTransportInfo" -> {
            if (onPlay == null && state == "TRANSITIONING" && loadingPolls.decrementAndGet() <= 0) {
                state = if (autoPlayOnSetUri) "PLAYING" else "STOPPED"
            }
            ok(action, "<CurrentTransportState>$state</CurrentTransportState><CurrentTransportStatus>$status</CurrentTransportStatus><CurrentSpeed>1</CurrentSpeed>")
        }
        "Play" -> if (busyPlays.getAndDecrement() > 0) fault(701) else {
            val watch = onPlay
            if (watch == null) state = "PLAYING" else {
                state = "TRANSITIONING"
                val playing = uri
                thread(isDaemon = true, name = "fake-tv-player") { watch(playing) }
            }
            ok(action)
        }
        "Stop" -> if (state == "NO_MEDIA_PRESENT") fault(701) else {
            state = "STOPPED"
            ok(action)
        }
        "GetProtocolInfo" -> ok(action, "<Source></Source><Sink>$sink</Sink>", "urn:schemas-upnp-org:service:ConnectionManager:1")
        else -> fault(401)
    }

    private fun ok(action: String, args: String = "", ns: String = DlnaController.AV_TRANSPORT_NS) = 200 to envelope(
        """<u:${action}Response xmlns:u="$ns">$args</u:${action}Response>"""
    )

    private fun fault(code: Int) = 500 to envelope(
        "<s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail>" +
            "<UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>$code</errorCode>" +
            "<errorDescription>Error $code</errorDescription></UPnPError></detail></s:Fault>"
    )

    private fun envelope(inner: String) =
        """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>$inner</s:Body></s:Envelope>"""

    private fun readLine(input: InputStream): String {
        val out = ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) out.write(c)
        }
        return out.toString(Charsets.ISO_8859_1.name())
    }

    override fun close() = server.close()

    private companion object {
        val CRLF = String(charArrayOf(13.toChar(), 10.toChar()))
    }
}
