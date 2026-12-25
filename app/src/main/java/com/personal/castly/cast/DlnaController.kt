package com.personal.castly.cast

import android.util.Log
import com.personal.castly.core.stream.MediaStreamServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Comandos UPnP/DLNA (SOAP) al TV: AVTransport, RenderingControl y ConnectionManager. */
object DlnaController {
    private const val TAG = "DlnaController"
    const val AV_TRANSPORT_NS = "urn:schemas-upnp-org:service:AVTransport:1"
    const val RENDERING_CONTROL_NS = "urn:schemas-upnp-org:service:RenderingControl:1"
    const val CONNECTION_MANAGER_NS = "urn:schemas-upnp-org:service:ConnectionManager:1"
    const val USER_AGENT = "DLNADOC/1.50 UPnP/1.0 Castly/1.5"
    const val CONTENT_TYPE = "text/xml; charset=utf-8"

    private const val COMMAND_TIMEOUT_MS = 6000
    private const val POLL_TIMEOUT_MS = 3000
    /**
     * SetAVTransportURI y Play: el TV puede tardar en abrir la URL, y una Samsung que ve un control
     * remoto nuevo no contesta hasta que el usuario acepta el aviso de acceso en pantalla.
     */
    private const val LOAD_TIMEOUT_MS = 15000
    private const val LOAD_POLLS = 8
    private const val PLAY_ATTEMPTS = 4
    /** Estados en los que no hace falta Stop antes de mandar otra URI. */
    private val IDLE_STATES = setOf("NO_MEDIA_PRESENT", "STOPPED")
    private const val STOP_POLL_MS = 500L
    private const val STOP_WAIT_MS = 3000L
    /** Con el Philips, 0,3 s entre Stop y SetAVTransportURI lo colgaba; 3 s no. */
    internal var stopSettleMs = 1500L

    /** Tipos con los que el MPEG-TS convertido se le ofrece al TV, en orden (video/mpeg es lo que manda Web Video Cast). */
    val TS_MIME_TYPES = listOf("video/mpeg", "video/mp2t", "video/vnd.dlna.mpeg-tts")
    val MP4_MIME_TYPES = listOf("video/mp4")

    /** Formatos que acepta cada TV (GetProtocolInfo, tal cual lo contestó) y el tipo que ya funcionó con él. */
    private val sinks = ConcurrentHashMap<String, String>()
    private val workingMimeTypes = ConcurrentHashMap<String, String>()

    private val ERROR_CODE = Regex("""<(?:\w+:)?errorCode(?:\s[^>]*)?>\s*(\d+)\s*</(?:\w+:)?errorCode>""")
    private val XML_ENTITY = Regex("""&(#[xX][0-9a-fA-F]+|#\d+|amp|lt|gt|quot|apos);""")
    /** Un patrón por argumento: se leen varios por segundo mientras el TV reproduce. */
    private val valuePatterns = ConcurrentHashMap<String, Regex>()

    data class SoapResponse(val httpCode: Int, val body: String) {
        val isOk: Boolean get() = httpCode in 200..299
        /** Código de error UPnP (701, 714, 716...) si el TV contestó con un SOAP Fault. */
        val upnpError: Int?
            get() = ERROR_CODE.find(body)?.groupValues?.get(1)?.toIntOrNull()
        val errorDescription: String? get() = value("errorDescription")

        /** Valor de un argumento de salida, sin prefijo de namespace y desescapado. */
        fun value(name: String): String? =
            valuePatterns.getOrPut(name) {
                Regex("""<(?:\w+:)?$name(?:\s[^>]*)?>(.*?)</(?:\w+:)?$name>""", RegexOption.DOT_MATCHES_ALL)
            }.find(body)?.groupValues?.get(1)?.let { unescapeXml(it).trim() }
    }

    sealed class CastResult {
        data object Ok : CastResult()
        data class Failed(val message: String) : CastResult()
    }

    /** Resumen de una respuesta para el informe del cast. */
    fun SoapResponse.summary(): String = when {
        httpCode == 0 -> "sin respuesta${body.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""}"
        isOk -> "OK"
        upnpError != null -> "error $upnpError${errorDescription?.let { " ($it)" } ?: ""}"
        else -> "HTTP $httpCode"
    }

    data class TransportInfo(val state: String, val status: String)

    data class PositionInfo(val positionMs: Long?, val durationMs: Long?, val trackUri: String?)

    fun escapeXml(text: String?): String {
        if (text == null) return ""
        return buildString(text.length) {
            for (ch in text) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&apos;")
                    '\t', '\n', '\r' -> append(ch)
                    // XML 1.0 prohíbe el resto de los caracteres de control (< 0x20) y U+FFFE/U+FFFF
                    else -> if (ch.code >= 0x20 && ch != '\uFFFE' && ch != '\uFFFF') append(ch)
                }
            }
        }
    }

    fun unescapeXml(text: String): String {
        if ('&' !in text) return text
        return XML_ENTITY.replace(text) { m ->
            when (val entity = m.groupValues[1]) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos" -> "'"
                else -> {
                    val code = if (entity.startsWith("#x", ignoreCase = true)) entity.substring(2).toIntOrNull(16)
                    else entity.substring(1).toIntOrNull()
                    code?.takeIf { Character.isValidCodePoint(it) }?.let { String(Character.toChars(it)) } ?: m.value
                }
            }
        }
    }

    /**
     * @param seekable false para streams continuos sin largo conocido (HLS convertido por
     *        MediaStreamServer): no se anuncia byte-seek, igual que Web Video Cast.
     */
    fun buildDidlLite(title: String, videoUrl: String, mimeType: String = "video/mp4", seekable: Boolean = true, subtitlesUrl: String? = null): String {
        // Sin DLNA.ORG_PN: declarar un perfil (p. ej. AVC_MP4_HP_HD_AAC) que el video no cumple hace
        // que los TVs estrictos lo rechacen; sin perfil, el TV lo decide al abrirlo.
        val features = if (seekable) MediaStreamServer.DlnaHeaders.SEEKABLE_FEATURES else "*"
        return """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns:dlna="urn:schemas-dlna-org:metadata-1-0/" xmlns:sec="http://www.sec.co.kr/">
  <item id="0" parentID="-1" restricted="1">
    <dc:title>${escapeXml(title)}</dc:title>
    <upnp:class>object.item.videoItem</upnp:class>
    <res protocolInfo="http-get:*:$mimeType:$features">${escapeXml(videoUrl)}</res>${subtitlesUrl?.let { subtitlesDidl(it) }.orEmpty()}
  </item>
</DIDL-Lite>"""
    }

    fun buildSoapEnvelope(body: String): String {
        return """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    $body
  </s:Body>
</s:Envelope>"""
    }

    private fun action(name: String, namespace: String = AV_TRANSPORT_NS, args: String = ""): String =
        """<u:$name xmlns:u="$namespace"><InstanceID>0</InstanceID>$args</u:$name>"""

    suspend fun sendCommand(
        controlUrl: String,
        action: String,
        body: String,
        timeoutMs: Int = COMMAND_TIMEOUT_MS,
        serviceType: String = AV_TRANSPORT_NS
    ): SoapResponse = withContext(Dispatchers.IO) {
        try {
            val bytes = buildSoapEnvelope(body).toByteArray(Charsets.UTF_8)
            val conn = LanNetwork.openConnection(controlUrl).apply {
                requestMethod = "POST"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                doOutput = true
                setFixedLengthStreamingMode(bytes.size)
                setRequestProperty("Content-Type", CONTENT_TYPE)
                // Con comillas, como exige UPnP (algunos stacks rechazan el SOAPAction sin ellas)
                setRequestProperty("SOAPAction", "\"$serviceType#$action\"")
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Connection", "close")
            }
            try {
                conn.outputStream.use { it.write(bytes) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                SoapResponse(code, stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty())
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            Log.w(TAG, "$action sin respuesta: ${e.message}")
            SoapResponse(0, e.message.orEmpty())
        }
    }

    /**
     * Subtítulos aparte: un segundo <res> en text/srt (lo leen LG, Sony y varios Philips) y
     * sec:CaptionInfoEx (Samsung). Un TV que no los entiende los ignora.
     */
    private fun subtitlesDidl(url: String): String {
        val u = escapeXml(url)
        return "\n    <res protocolInfo=\"http-get:*:text/srt:*\">$u</res>" +
            "\n    <sec:CaptionInfoEx sec:type=\"srt\">$u</sec:CaptionInfoEx>"
    }

    /**
     * Stop + SetAVTransportURI + Play. Prueba los [mimeTypes] en orden mientras el TV conteste 714
     * (tipo no soportado); [onMimeType] avisa cuál se ofrece en cada intento, para que el servidor
     * responda con el mismo Content-Type. [trace] recibe cada paso y lo que contestó el TV.
     */

    suspend fun cast(
        device: DiscoveredDevice,
        videoUrl: String,
        title: String,
        mimeTypes: List<String>,
        seekable: Boolean,
        subtitlesUrl: String? = null,
        trace: (String) -> Unit = {},
        onMimeType: (String) -> Unit = {}
    ): CastResult = withContext(Dispatchers.IO) {
        val control = device.avTransportControlUrl

        // 1. Stop solo si el TV tiene algo andando: hay TVs que no aceptan una URI nueva mientras
        //    reproducen otra (705). Y hay que darle tiempo a que termine de parar: el Philips
        //    43PFG5102 que recibe la URI mientras todavía procesa un Stop queda en TRANSITIONING
        //    para siempre sin pedir el video, y solo se arregla desenchufándolo.
        val before = getTransportInfo(control)
        trace("Estado antes de mandar: ${before?.let { "${it.state} / ${it.status}" } ?: "sin respuesta"}")
        if (before == null || before.state !in IDLE_STATES) {
            trace("Stop: ${sendCommand(control, "Stop", action("Stop")).summary()}")
            trace("Después del Stop: ${waitUntilIdle(control)}")
        }

        // 2. SetAVTransportURI
        var accepted: String? = null
        var failure: SoapResponse? = null
        for (mime in mimeTypes) {
            onMimeType(mime)
            val didl = buildDidlLite(title, videoUrl, mime, seekable, subtitlesUrl)
            val args = "<CurrentURI>${escapeXml(videoUrl)}</CurrentURI><CurrentURIMetaData>${escapeXml(didl)}</CurrentURIMetaData>"
            val response = sendCommand(control, "SetAVTransportURI", action("SetAVTransportURI", args = args), LOAD_TIMEOUT_MS)
            trace("SetAVTransportURI como $mime: ${response.summary()}")
            if (response.isOk) {
                accepted = mime
                break
            }
            failure = response
            if (response.upnpError != 714) break // cambiar el tipo solo arregla el 714
            Log.w(TAG, "El TV no acepta $mime (714), probando el siguiente tipo")
        }
        if (accepted == null) return@withContext CastResult.Failed(describeFailure(failure))
        workingMimeTypes[device.id] = accepted
        Log.i(TAG, "SetAVTransportURI aceptado como $accepted")

        // 3. Esperar a que el TV termine de cargar la URI: un Play antes de tiempo da 701
        var loaded: TransportInfo? = null
        for (i in 1..LOAD_POLLS) {
            loaded = getTransportInfo(control)
            if (loaded != null && loaded.state != "TRANSITIONING") break
            delay(500)
        }
        trace("Estado antes de Play: ${loaded?.let { "${it.state} / ${it.status}" } ?: "sin respuesta"}")
        if (loaded?.state == "PLAYING") {
            trace("El TV ya está reproduciendo tras SetAVTransportURI")
            return@withContext CastResult.Ok
        }

        // 4. Play, reintentando mientras el TV siga ocupado (701)
        var play = SoapResponse(0, "")
        for (attempt in 1..PLAY_ATTEMPTS) {
            play = sendCommand(control, "Play", action("Play", args = "<Speed>1</Speed>"), LOAD_TIMEOUT_MS)
            trace("Play: ${play.summary()}")
            if (play.isOk || play.upnpError != 701) break
            Log.w(TAG, "Play devolvió 701 (el TV sigue cargando), intento $attempt")
            delay(1000)
        }
        if (!play.isOk) return@withContext CastResult.Failed(describeFailure(play))
        CastResult.Ok
    }

    /** 705 "Transport locked" después de un Stop: el TV quedó colgado con el video anterior y no acepta nada hasta reiniciarlo. */
    const val TV_LOCKED = "El TV quedó trabado con el video anterior. Apagalo y prendelo (o desenchufalo un momento) y mandá el video de nuevo."

    /** Qué decirle al usuario según lo que contestó el TV. */
    internal fun describeFailure(response: SoapResponse?): String {
        if (response == null || response.httpCode == 0) {
            return "El TV no respondió. Si en la pantalla apareció un aviso pidiendo permiso, aceptalo y probá de nuevo."
        }
        return when (response.upnpError) {
            714 -> "El TV no acepta este formato de video."
            716 -> "El TV no pudo abrir el video."
            701 -> "El TV está ocupado. Probá de nuevo en unos segundos."
            705 -> TV_LOCKED
            null -> when (response.httpCode) {
                401, 403 -> "El TV no dio permiso. Si en la pantalla apareció un aviso, aceptalo y probá de nuevo."
                404 -> "El TV no reconoció el pedido. Buscá el TV de nuevo y volvé a elegirlo."
                else -> "El TV rechazó el video (HTTP ${response.httpCode})."
            }
            else -> "El TV rechazó el video (error ${response.upnpError}" +
                (response.errorDescription?.let { ": $it" } ?: "") + ")."
        }
    }

    /**
     * Ordena los tipos a ofrecer: primero el que ya funcionó con este TV, después los que el TV
     * declara aceptar y al final el resto (muchos TVs declaran listas incompletas).
     */
    internal fun orderMimeTypes(candidates: List<String>, sink: Set<String>?, preferred: String?): List<String> {
        val bySink = if (sink == null) candidates else candidates.sortedBy { if (it.lowercase() in sink) 0 else 1 }
        return if (preferred != null && preferred in candidates) listOf(preferred) + (bySink - preferred) else bySink
    }

    /** Tipos a probar con [device], consultando una vez qué formatos acepta. */
    suspend fun mimeTypesFor(device: DiscoveredDevice, candidates: List<String>): List<String> {
        val sink = sinks[device.id] ?: getProtocolInfo(device)?.also { sinks[device.id] = it }
        return orderMimeTypes(candidates, sink?.let(::parseSink), workingMimeTypes[device.id])
    }

    /** El Sink de GetProtocolInfo que ya contestó [device] (para el informe); null si no se le preguntó o no contestó. */
    fun knownProtocolInfo(device: DiscoveredDevice): String? = sinks[device.id]

    /** El Sink de GetProtocolInfo ("http-get:*:video/mp4:*,..."); null si el TV no contesta. */
    suspend fun getProtocolInfo(device: DiscoveredDevice): String? {
        if (device.connectionManagerControlUrl.isBlank()) return null
        val response = sendCommand(
            device.connectionManagerControlUrl, "GetProtocolInfo",
            """<u:GetProtocolInfo xmlns:u="$CONNECTION_MANAGER_NS"></u:GetProtocolInfo>""",
            POLL_TIMEOUT_MS, CONNECTION_MANAGER_NS
        )
        if (!response.isOk) return null
        return response.value("Sink").orEmpty()
    }

    /** "http-get:*:video/mp4:*,http-get:*:video/mpeg:DLNA..." -> {video/mp4, video/mpeg} */
    internal fun parseSink(sink: String): Set<String> =
        sink.split(',').mapNotNull { entry -> entry.trim().split(':').getOrNull(2)?.lowercase()?.takeIf { it.isNotBlank() } }.toSet()

    suspend fun getTransportInfo(device: DiscoveredDevice): TransportInfo? = getTransportInfo(device.avTransportControlUrl)

    /**
     * Espera a que el TV diga que paró (hasta [STOP_WAIT_MS]) y le da [stopSettleMs] más para
     * terminar de soltar lo anterior. Devuelve el último estado, para el informe.
     */
    private suspend fun waitUntilIdle(controlUrl: String): String {
        var info: TransportInfo? = null
        val polls = (STOP_WAIT_MS / STOP_POLL_MS).toInt()
        for (i in 1..polls) {
            delay(STOP_POLL_MS)
            info = getTransportInfo(controlUrl)
            if (info != null && info.state in IDLE_STATES) break
        }
        delay(stopSettleMs)
        return info?.state ?: "sin respuesta"
    }

    private suspend fun getTransportInfo(controlUrl: String): TransportInfo? {
        val response = sendCommand(controlUrl, "GetTransportInfo", action("GetTransportInfo"), POLL_TIMEOUT_MS)
        if (!response.isOk) return null
        val state = response.value("CurrentTransportState") ?: return null
        return TransportInfo(state, response.value("CurrentTransportStatus") ?: "OK")
    }

    /** Posición y duración según el TV. null si el TV no responde. */
    suspend fun getPositionInfo(device: DiscoveredDevice): PositionInfo? {
        val response = sendCommand(device.avTransportControlUrl, "GetPositionInfo", action("GetPositionInfo"), POLL_TIMEOUT_MS)
        if (!response.isOk) return null
        return PositionInfo(
            parseUpnpTimeOrNull(response.value("RelTime")),
            parseUpnpTimeOrNull(response.value("TrackDuration")),
            response.value("TrackURI")?.takeIf { it.isNotBlank() }
        )
    }

    suspend fun play(device: DiscoveredDevice): Boolean =
        sendCommand(device.avTransportControlUrl, "Play", action("Play", args = "<Speed>1</Speed>")).isOk

    suspend fun pause(device: DiscoveredDevice): Boolean =
        sendCommand(device.avTransportControlUrl, "Pause", action("Pause")).isOk

    suspend fun stop(device: DiscoveredDevice): Boolean =
        sendCommand(device.avTransportControlUrl, "Stop", action("Stop")).isOk

    suspend fun seek(device: DiscoveredDevice, positionMs: Long): Boolean {
        val totalSeconds = positionMs / 1000
        val target = String.format(Locale.US, "%02d:%02d:%02d", totalSeconds / 3600, (totalSeconds % 3600) / 60, totalSeconds % 60)
        val args = "<Unit>REL_TIME</Unit><Target>$target</Target>"
        return sendCommand(device.avTransportControlUrl, "Seek", action("Seek", args = args)).isOk
    }

    suspend fun getVolume(device: DiscoveredDevice): Int? {
        if (device.renderingControlUrl.isBlank()) return null
        val response = sendCommand(
            device.renderingControlUrl, "GetVolume",
            action("GetVolume", RENDERING_CONTROL_NS, "<Channel>Master</Channel>"), POLL_TIMEOUT_MS, RENDERING_CONTROL_NS
        )
        return if (response.isOk) response.value("CurrentVolume")?.toIntOrNull() else null
    }

    suspend fun setVolume(device: DiscoveredDevice, volume: Int): Boolean {
        if (device.renderingControlUrl.isBlank()) return false
        val args = "<Channel>Master</Channel><DesiredVolume>${volume.coerceIn(0, 100)}</DesiredVolume>"
        return sendCommand(
            device.renderingControlUrl, "SetVolume", action("SetVolume", RENDERING_CONTROL_NS, args), POLL_TIMEOUT_MS, RENDERING_CONTROL_NS
        ).isOk
    }

    suspend fun getMute(device: DiscoveredDevice): Boolean? {
        if (device.renderingControlUrl.isBlank()) return null
        val response = sendCommand(
            device.renderingControlUrl, "GetMute",
            action("GetMute", RENDERING_CONTROL_NS, "<Channel>Master</Channel>"), POLL_TIMEOUT_MS, RENDERING_CONTROL_NS
        )
        return if (response.isOk) parseMute(response.value("CurrentMute")) else null
    }

    suspend fun setMute(device: DiscoveredDevice, muted: Boolean): Boolean {
        if (device.renderingControlUrl.isBlank()) return false
        return sendCommand(
            device.renderingControlUrl, "SetMute",
            muteActionBody(muted), POLL_TIMEOUT_MS, RENDERING_CONTROL_NS
        ).isOk
    }

    internal fun muteActionBody(muted: Boolean): String =
        action("SetMute", RENDERING_CONTROL_NS, "<Channel>Master</Channel><DesiredMute>${if (muted) "1" else "0"}</DesiredMute>")

    internal fun parseMute(raw: String?): Boolean? = when (raw?.trim()?.lowercase()) {
        "1", "true", "yes" -> true
        "0", "false", "no" -> false
        else -> null
    }

    /** "H:MM:SS", "HH:MM:SS.mmm" o "NOT_IMPLEMENTED" -> milisegundos, o null si no se puede leer. */
    fun parseUpnpTimeOrNull(value: String?): Long? {
        val parts = value?.trim()?.split(":") ?: return null
        if (parts.size != 3) return null
        val h = parts[0].toLongOrNull() ?: return null
        val m = parts[1].toLongOrNull() ?: return null
        val s = parts[2].toDoubleOrNull() ?: return null
        if (h < 0 || m < 0 || s < 0.0 || !s.isFinite()) return null
        return (h * 3600 + m * 60) * 1000 + (s * 1000).toLong()
    }

}
