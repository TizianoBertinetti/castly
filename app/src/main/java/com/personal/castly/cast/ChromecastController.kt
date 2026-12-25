package com.personal.castly.cast

import android.util.Log
import com.personal.castly.core.stream.MediaStreamServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Controlador equivalente a [DlnaController] y [WebReceiverController] para dispositivos Google Cast /
 * Chromecast usando [ChromecastClient] (Cast V2 TLS puerto `8009`).
 */
object ChromecastController {

    private const val TAG = "ChromecastController"
    private val clientLock = Any()
    private var activeKey: String? = null
    private var activeClient: ChromecastClient? = null

    fun isChromecast(device: DiscoveredDevice): Boolean =
        device.id.startsWith(CastV2Protocol.CAST_DEVICE_ID_PREFIX) || isChromecastLocation(device.locationUrl)

    fun isChromecastLocation(locationUrl: String): Boolean =
        locationUrl.startsWith(CastV2Protocol.CAST_LOCATION_SCHEME, ignoreCase = true)

    fun mimeTypesFor(candidates: List<String>): List<String> = candidates

    /** Cómo nombrar el equipo en la UI y en los mensajes: un Google TV no es "un Chromecast" para el usuario. */
    fun kindLabel(device: DiscoveredDevice): String = if (device.androidTvRemote) "Google TV" else "Chromecast"

    fun knownProtocolInfo(device: DiscoveredDevice): String {
        val model = device.modelName.takeIf { it.isNotBlank() } ?: kindLabel(device)
        return if (device.androidTvRemote) "Google Cast V2 ($model, Google TV)" else "Google Cast V2 ($model)"
    }

    suspend fun cast(
        device: DiscoveredDevice,
        streamUrl: String,
        title: String,
        mimeTypes: List<String>,
        seekable: Boolean,
        subtitlesUrl: String?,
        trace: (String) -> Unit,
        onMimeSelected: (String) -> Unit
    ): DlnaController.CastResult = withContext(Dispatchers.IO) {
        val endpoint = CastV2Protocol.parseLocationUrl(device.locationUrl)
            ?: CastV2Protocol.CastEndpoint(
                host = device.address,
                port = CastV2Protocol.DEFAULT_PORT,
                deviceId = device.id.removePrefix(CastV2Protocol.CAST_DEVICE_ID_PREFIX),
                friendlyName = device.friendlyName,
                modelName = device.modelName
            )
        if (!CastV2Protocol.isLocalCastHost(endpoint.host)) {
            return@withContext DlnaController.CastResult.Failed("La dirección del Chromecast no pertenece a la red local.")
        }

        val session = MediaStreamServer.sessionForUrl(streamUrl)
        if (session?.kind == MediaStreamServer.Kind.SCREEN_MIRROR || streamUrl.endsWith("/screen.ts")) {
            return@withContext DlnaController.CastResult.Failed(
                "Chromecast no admite espejo por DLNA desde acá. Usá la opción de pantalla inalámbrica de Android o el receptor web por QR."
            )
        }
        if (session?.kind == MediaStreamServer.Kind.WEBSOCKET_TS || streamUrl.endsWith("/live.ts")) {
            return@withContext DlnaController.CastResult.Failed(
                "Chromecast no reproduce streams WebSocket en vivo. Probá con el receptor web por QR o un Smart TV DLNA."
            )
        }

        val isHls = session?.hls != null
        val contentUrl = if (isHls) {
            streamUrl.substringBeforeLast('/') + "/playlist.m3u8"
        } else {
            streamUrl
        }
        val contentType = if (isHls) {
            "application/x-mpegurl"
        } else {
            mimeTypes.firstOrNull() ?: session?.contentType ?: "video/mp4"
        }
        val hlsSegmentFormat = if (isHls) {
            if (session!!.hls!!.playlist.isFragmentedMp4) "fmp4" else "ts"
        } else {
            null
        }
        val isLive = session?.isLive == true || !seekable
        val startTimeSec = if (!isLive && !isHls && session != null && session.startOffsetSec > 0.0) {
            session.startOffsetSec
        } else {
            0.0
        }
        val subtitlesVttUrl = session?.subtitles?.let {
            streamUrl.substringBeforeLast('/') + "/sub.vtt"
        } ?: subtitlesUrl?.replace("/sub.srt", "/sub.vtt")

        onMimeSelected(contentType)

        try {
            trace("Conectando con ${kindLabel(device)} '${device.friendlyName}' (${endpoint.host}:${endpoint.port})…")
            val client = getOrConnectClient(endpoint)
            trace("Abriendo receptor de video y cargando stream ($contentType)…")
            val loadResult = client.load(
                contentUrl = contentUrl,
                contentType = contentType,
                title = title,
                isLive = isLive,
                startTimeSec = startTimeSec,
                hlsSegmentFormat = hlsSegmentFormat,
                subtitlesVttUrl = subtitlesVttUrl,
                subtitlesLanguage = session?.subtitles?.language
            )
            if (loadResult.isFailure) trace("Lo que mandó el TV: ${client.inboundSummary()}")
            if (loadResult.isSuccess) {
                trace("${kindLabel(device)} aceptó el video")
                DlnaController.CastResult.Ok
            } else {
                val msg = loadResult.exceptionOrNull()?.message ?: "${kindLabel(device)} no pudo reproducir este video."
                trace("${kindLabel(device)} rechazó el envío: $msg")
                DlnaController.CastResult.Failed(msg)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error conectando o enviando a ${kindLabel(device)} ${device.friendlyName}: ${e.message}")
            closeClientFor(endpoint)
            DlnaController.CastResult.Failed(
                e.message ?: "No se pudo conectar con '${device.friendlyName}'. Verificá que siga en el mismo Wi-Fi."
            )
        }
    }

    suspend fun getTransportInfo(device: DiscoveredDevice): DlnaController.TransportInfo? = withContext(Dispatchers.IO) {
        val client = currentClientFor(device) ?: return@withContext null
        if (!client.isAlive()) return@withContext null
        val receiver = client.latestReceiverStatus()
        if (receiver?.appId != null && receiver.appId != CastV2Protocol.DEFAULT_MEDIA_RECEIVER_APP_ID) {
            return@withContext DlnaController.TransportInfo("STOPPED", "OK")
        }
        val status = client.refreshMediaStatus() ?: run {
            // Con un estado guardado, lo que pasó es que no contestó a tiempo: no está parado
            val stopped = client.isAlive() && client.latestMediaStatus() == null
            return@withContext if (stopped) DlnaController.TransportInfo("STOPPED", "OK") else null
        }
        CastV2Protocol.toTransportInfo(status)
    }

    fun getPositionInfo(device: DiscoveredDevice): DlnaController.PositionInfo? {
        val client = currentClientFor(device) ?: return null
        val media = client.latestMediaStatus() ?: return null
        return DlnaController.PositionInfo(
            positionMs = media.currentTimeMs,
            durationMs = media.durationMs,
            trackUri = media.contentId
        )
    }

    fun getVolume(device: DiscoveredDevice): Int? =
        currentClientFor(device)?.latestReceiverStatus()?.volumeLevel

    fun getMute(device: DiscoveredDevice): Boolean? =
        currentClientFor(device)?.latestReceiverStatus()?.muted

    suspend fun play(device: DiscoveredDevice): Boolean = withContext(Dispatchers.IO) {
        currentClientFor(device)?.play() == true
    }

    suspend fun pause(device: DiscoveredDevice): Boolean = withContext(Dispatchers.IO) {
        currentClientFor(device)?.pause() == true
    }

    suspend fun seek(device: DiscoveredDevice, positionMs: Long): Boolean = withContext(Dispatchers.IO) {
        currentClientFor(device)?.seek(positionMs) == true
    }

    suspend fun setVolume(device: DiscoveredDevice, level: Int): Boolean = withContext(Dispatchers.IO) {
        currentClientFor(device)?.setVolume(level) == true
    }

    suspend fun setMute(device: DiscoveredDevice, muted: Boolean): Boolean = withContext(Dispatchers.IO) {
        currentClientFor(device)?.setMute(muted) == true
    }

    suspend fun stop(device: DiscoveredDevice): Boolean = withContext(Dispatchers.IO) {
        val client = currentClientFor(device) ?: return@withContext false
        val stopped = runCatching { client.stopApp() }.getOrDefault(false)
        closeClient()
        stopped
    }

    private fun keyFor(device: DiscoveredDevice): String? {
        val endpoint = CastV2Protocol.parseLocationUrl(device.locationUrl)
        return if (endpoint != null) {
            "${endpoint.host}:${endpoint.port}"
        } else if (device.address.isNotBlank()) {
            "${device.address}:${CastV2Protocol.DEFAULT_PORT}"
        } else {
            null
        }
    }

    private fun currentClientFor(device: DiscoveredDevice): ChromecastClient? {
        val key = keyFor(device) ?: return null
        synchronized(clientLock) {
            return if (activeKey == key) activeClient else null
        }
    }

    private fun getOrConnectClient(endpoint: CastV2Protocol.CastEndpoint): ChromecastClient {
        val key = "${endpoint.host}:${endpoint.port}"
        val stale: ChromecastClient?
        synchronized(clientLock) {
            val current = activeClient
            if (activeKey == key && current != null && current.isAlive()) {
                return current
            }
            stale = current
            activeClient = null
            activeKey = null
        }
        stale?.close()

        val created = ChromecastClient(endpoint.host, endpoint.port)
        created.connect()
        synchronized(clientLock) {
            activeClient?.close()
            activeKey = key
            activeClient = created
        }
        return created
    }

    private fun closeClientFor(endpoint: CastV2Protocol.CastEndpoint) {
        val key = "${endpoint.host}:${endpoint.port}"
        val toClose: ChromecastClient?
        synchronized(clientLock) {
            if (activeKey != key) return
            toClose = activeClient
            activeClient = null
            activeKey = null
        }
        toClose?.close()
    }

    private fun closeClient() {
        val toClose: ChromecastClient?
        synchronized(clientLock) {
            toClose = activeClient
            activeClient = null
            activeKey = null
        }
        toClose?.close()
    }
}
