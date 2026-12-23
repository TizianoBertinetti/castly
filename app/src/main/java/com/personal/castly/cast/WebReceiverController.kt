package com.personal.castly.cast

import android.util.Log
import com.personal.castly.core.stream.ConnectedWebReceiver
import com.personal.castly.core.stream.MediaStreamServer
import com.personal.castly.core.stream.WebReceiverCommand
import com.personal.castly.core.stream.WebReceiverHub
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI

/**
 * Controlador equivalente a [DlnaController] para enviar videos y comandos de reproducción hacia el
 * navegador web vinculado mediante [WebReceiverHub]. No requiere abrir sockets adicionales hacia la TV.
 */
object WebReceiverController {

    private const val TAG = "WebReceiverController"
    private const val COMMAND_DELIVERY_TIMEOUT_MS = 6_000L
    private const val STOP_DELIVERY_TIMEOUT_MS = 1_000L

    const val WEB_DEVICE_ID_PREFIX = "web-receiver:"
    const val WEB_LOCATION_SCHEME = "castly-web://"
    const val WEB_LOCATION_URL = "castly-web://receiver"

    fun isWebReceiver(device: DiscoveredDevice): Boolean =
        device.id.startsWith(WEB_DEVICE_ID_PREFIX) || isWebReceiverLocation(device.locationUrl)

    fun isWebReceiverLocation(locationUrl: String): Boolean =
        locationUrl.startsWith(WEB_LOCATION_SCHEME, ignoreCase = true)

    fun activeDevice(): DiscoveredDevice? =
        WebReceiverHub.currentBrowser()?.let(::toDiscoveredDevice)

    fun deviceById(id: String): DiscoveredDevice? {
        if (!id.startsWith(WEB_DEVICE_ID_PREFIX)) return null
        val browser = WebReceiverHub.currentBrowser() ?: return null
        val mapped = toDiscoveredDevice(browser)
        return mapped.takeIf { it.id == id }
    }

    private fun toDiscoveredDevice(browser: ConnectedWebReceiver): DiscoveredDevice = DiscoveredDevice(
        id = "$WEB_DEVICE_ID_PREFIX${browser.deviceId}",
        friendlyName = browser.name,
        manufacturer = "Navegador web",
        modelName = browser.ip,
        address = browser.ip,
        locationUrl = WEB_LOCATION_URL,
        avTransportControlUrl = "",
        renderingControlUrl = "",
        connectionManagerControlUrl = "",
        server = if (browser.mseSupported == false) "WebReceiver (HTML5)" else "WebReceiver (HTML5 / MSE)"
    )

    fun mimeTypesFor(candidates: List<String>): List<String> {
        val hasMp2t = candidates.any { it.equals("video/mp2t", ignoreCase = true) || it.equals("video/mpeg", ignoreCase = true) }
        return if (hasMp2t) {
            listOf("video/mp2t") + candidates.filterNot { it.equals("video/mp2t", ignoreCase = true) }
        } else {
            candidates
        }
    }

    fun knownProtocolInfo(): String {
        val mse = WebReceiverHub.currentBrowser()?.mseSupported
        return when (mse) {
            true -> "Castly WebReceiver (HTML5 / MSE activo)"
            false -> "Castly WebReceiver (HTML5 sin MSE)"
            null -> "Castly WebReceiver (HTML5 / MSE)"
        }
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
        val browser = WebReceiverHub.currentBrowser()
        if (browser == null || "$WEB_DEVICE_ID_PREFIX${browser.deviceId}" != device.id) {
            return@withContext DlnaController.CastResult.Failed(
                "La pantalla web se desconectó. Volvé a vincularla desde el QR."
            )
        }

        val session = MediaStreamServer.sessionForUrl(streamUrl)
        val relUrl = toRelativePath(streamUrl)
        val mode = resolvePlaybackMode(session, relUrl)
        val hlsUrl = session?.let { MediaStreamServer.hlsPlaylistUrlFor(it) }
        val supportsNativeHls = hlsUrl != null && browser.nativeHlsSupported == true
        if (mode != "native" && browser.mseSupported == false && !supportsNativeHls) {
            return@withContext DlnaController.CastResult.Failed(
                "El navegador '${browser.name}' no soporta MSE ni HLS nativo para este formato. Probá con MP4 o usá Chrome/Edge."
            )
        }

        val selectedMime = mimeTypes.firstOrNull() ?: if (mode == "native") "video/mp4" else "video/mp2t"
        onMimeSelected(selectedMime)

        val subVttUrl = session?.let { MediaStreamServer.subtitlesVttUrlFor(it) }
            ?: subtitlesUrl?.let { toRelativePath(it).replace("/sub.srt", "/sub.vtt") }
        val durationMs = ((session?.durationSec ?: 0.0) * 1000).toLong()
        val startOffsetMs = ((session?.startOffsetSec ?: 0.0) * 1000).toLong()
        val isScreenMirror = session?.kind == MediaStreamServer.Kind.SCREEN_MIRROR || relUrl.endsWith("/screen.ts")
        val prefs = WebReceiverHub.displayPrefs.value
        val effectiveRate = if (mode == "mpegts_live" || isScreenMirror) 1.0f else prefs.playbackRate

        trace("Mandando video al navegador '${browser.name}' (modo=$mode)")
        val seq = WebReceiverHub.enqueue(
            WebReceiverCommand.Load(
                url = relUrl,
                trackUri = streamUrl,
                title = title,
                mimeType = selectedMime,
                mode = mode,
                seekable = seekable,
                durationMs = durationMs,
                startOffsetMs = startOffsetMs,
                subtitlesUrl = subVttUrl,
                isScreenMirror = isScreenMirror,
                hlsUrl = hlsUrl,
                playbackRate = effectiveRate,
                aspectFit = prefs.aspectFit.wireValue,
                subSize = prefs.subtitleSize.wireValue,
                subColor = prefs.subtitleColor.wireValue,
                subBg = prefs.subtitleBackground.wireValue
            )
        )
        val delivered = WebReceiverHub.awaitDelivered(seq, COMMAND_DELIVERY_TIMEOUT_MS)
        if (delivered) {
            trace("El navegador recibió el video")
            DlnaController.CastResult.Ok
        } else {
            Log.w(TAG, "El navegador ${browser.name} no retiró el comando Load a tiempo")
            DlnaController.CastResult.Failed(
                "La pantalla web no respondió a tiempo. Verificá que la pestaña siga abierta."
            )
        }
    }

    fun getTransportInfo(): DlnaController.TransportInfo? {
        val telemetry = WebReceiverHub.currentTelemetry() ?: return null
        return DlnaController.TransportInfo(state = telemetry.state, status = telemetry.status)
    }

    fun getPositionInfo(): DlnaController.PositionInfo? {
        val telemetry = WebReceiverHub.currentTelemetry() ?: return null
        return DlnaController.PositionInfo(
            positionMs = telemetry.positionMs,
            durationMs = telemetry.durationMs,
            trackUri = telemetry.trackUri
        )
    }

    fun getVolume(): Int? = WebReceiverHub.currentTelemetry()?.volume

    fun getMute(): Boolean? = WebReceiverHub.currentTelemetry()?.muted

    fun play(): Boolean {
        if (!WebReceiverHub.isConnected()) return false
        WebReceiverHub.enqueue(WebReceiverCommand.Play)
        return true
    }

    fun pause(): Boolean {
        if (!WebReceiverHub.isConnected()) return false
        WebReceiverHub.enqueue(WebReceiverCommand.Pause)
        return true
    }

    fun seek(positionMs: Long): Boolean {
        if (!WebReceiverHub.isConnected()) return false
        WebReceiverHub.enqueue(WebReceiverCommand.Seek(positionMs.coerceAtLeast(0L)))
        return true
    }

    fun setVolume(level: Int): Boolean {
        if (!WebReceiverHub.isConnected()) return false
        WebReceiverHub.enqueue(WebReceiverCommand.Volume(level.coerceIn(0, 100)))
        return true
    }

    fun setMute(muted: Boolean): Boolean {
        if (!WebReceiverHub.isConnected()) return false
        WebReceiverHub.enqueue(WebReceiverCommand.Mute(muted))
        return true
    }

    suspend fun stop(): Boolean = withContext(Dispatchers.IO) {
        if (!WebReceiverHub.isConnected()) return@withContext false
        val seq = WebReceiverHub.enqueue(WebReceiverCommand.Stop)
        WebReceiverHub.awaitDelivered(seq, STOP_DELIVERY_TIMEOUT_MS)
        true
    }

    private fun resolvePlaybackMode(session: MediaStreamServer.Session?, relUrl: String): String {
        if (session != null) {
            return when {
                session.kind == MediaStreamServer.Kind.SCREEN_MIRROR ||
                    session.kind == MediaStreamServer.Kind.WEBSOCKET_TS ||
                    session.hls?.playlist?.isLive == true -> "mpegts_live"
                session.kind == MediaStreamServer.Kind.HLS_TS || session.kind == MediaStreamServer.Kind.CONVERTED_FILE -> "mpegts_vod"
                else -> "native"
            }
        }
        return when {
            relUrl.endsWith("/screen.ts") || relUrl.endsWith("/live.ts") -> "mpegts_live"
            relUrl.endsWith("/stream.ts") -> "mpegts_vod"
            else -> "native"
        }
    }

    internal fun toRelativePath(url: String): String =
        if (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) {
            runCatching { URI(url).rawPath }.getOrNull()?.takeIf { it.isNotEmpty() } ?: url
        } else {
            url
        }
}
