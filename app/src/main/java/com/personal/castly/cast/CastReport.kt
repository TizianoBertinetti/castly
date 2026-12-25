package com.personal.castly.cast

import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.convert.ConvertMode
import com.personal.castly.core.stream.MediaStreamServer
import com.personal.castly.core.stream.StreamStats
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Qué pasó en un envío al TV: lo que contestó el TV, qué le pidió al celular y qué falló al bajar
 * el video de la página. Cuando algo sale mal, [diagnose] da la causa más probable en palabras
 * simples y [toText] arma el informe para mandar por WhatsApp: el TV puede estar en otra casa y
 * no hay logs para mirar.
 *
 * Lógica pura (el reloj se pasa como parámetro) para poder testearla.
 */
class CastReport(
    val device: DiscoveredDevice,
    val video: VideoUrl,
    private val clock: () -> Long = System::currentTimeMillis
) {
    /** Lo que pasó con el video; sus tiempos cuentan desde el mismo inicio que el informe. */
    val stats = StreamStats(clock)
    private val startedAt = stats.startedAt

    data class Diagnosis(val title: String, val advice: String)

    /** Lo último que se le mandó al TV (cambia en cada salto de HLS). */
    @Volatile var stream: MediaStreamServer.Session? = null
        private set
    @Volatile var streamUrl: String? = null
        private set
    /** ms desde el inicio en que arrancó el stream actual. */
    @Volatile private var streamStartedAtMs = 0L
    /** Sink de GetProtocolInfo: los formatos que el TV dice aceptar. */
    @Volatile var protocolInfo: String? = null
    @Volatile var prepareError: String? = null
        private set
    @Volatile var castError: String? = null
        private set
    /** ms desde el inicio en que el TV dijo PLAYING por primera vez; -1 si nunca. */
    @Volatile var playingAtMs = -1L
        private set
    /** Cómo terminó (el mensaje que vio el usuario); null mientras sigue. */
    @Volatile var result: String? = null
        private set

    val reachedPlaying: Boolean get() = playingAtMs >= 0

    /** Terminó por algo que el usuario tiene que saber (no por un Stop, el fin del video u otro cast). */
    val failed: Boolean get() = result.let {
        it != null && (it !in QUIET_ENDINGS || it == PlaybackWatcher.STOPPED_ON_TV && (pageEndedTheStream || phoneDroppedTheStream))
    }

    /** Conexiones con el TV que cortó el celular al rearmar su red (no el TV ni la página). */
    private fun phoneDrops(since: Long = 0) =
        stats.connections.filter { it.atMs >= since && it.end?.startsWith(MediaStreamServer.PHONE_NETWORK_DROP) == true }

    private val phoneDroppedTheStream: Boolean get() = stats.lastPhoneDropAtMs.let { it >= 0 && it >= streamStartedAtMs }

    /** El stream actual terminó porque la página dejó de entregar el video: para el TV es un fin normal. */
    private val pageEndedTheStream: Boolean get() = stats.sourceEnded.let { it != null && it.first >= streamStartedAtMs }

    private val events = CopyOnWriteArrayList<String>()
    private val skippedEvents = AtomicInteger()
    @Volatile private var lastTvState: String? = null

    fun step(text: String) {
        if (events.size < MAX_EVENTS) events += "+${seconds(now())} $text" else skippedEvents.incrementAndGet()
    }

    fun prepareFailed(message: String) {
        prepareError = message
        step("No se pudo preparar el video: $message")
    }

    fun castFailed(message: String) {
        castError = message
    }

    fun streamReady(session: MediaStreamServer.Session, url: String) {
        val first = stream == null
        stream = session
        streamUrl = url
        streamStartedAtMs = now()
        step(if (first) "Video listo para el TV: ${describeKind(session)}" else "Stream nuevo desde ${clockTime((session.startOffsetSec * 1000).toLong())} (salto)")
    }

    /** Lo que contestó el TV en una consulta; solo se anotan los cambios. */
    fun tvState(state: String?, status: String?, positionMs: Long?) {
        if (state == "PLAYING" && playingAtMs < 0) playingAtMs = now()
        val key = if (state == null) "sin respuesta" else if (status.isNullOrBlank() || status == "OK") state else "$state / $status"
        if (key == lastTvState) return
        lastTvState = key
        step("TV: $key" + (positionMs?.takeIf { it > 0 }?.let { " en ${clockTime(it)}" } ?: ""))
    }

    fun finish(message: String) {
        if (result != null) return
        result = message
        step("Fin: $message")
    }

    private fun now() = clock() - startedAt

    // ── Diagnóstico ──────────────────────────────────────────────────────────

    /** La culpa fue de la página (no abrió o no entregó el video), no de la tele ni del Wi-Fi de la casa. */
    val siteFault: Boolean
        get() = prepareError != null || (castError == null && failed && !reachedPlaying && diagnose().title.startsWith("La página"))

    fun diagnose(): Diagnosis {
        prepareError?.let { return prepareDiagnosis(it) }
        castError?.let {
            if (it == DlnaController.TV_LOCKED) return Diagnosis("El TV quedó trabado", it)
            return Diagnosis("El TV no aceptó el video", "$it Si vuelve a pasar, probá con otra fuente de la página.")
        }
        when (result) {
            null -> return Diagnosis("Se está mandando", "El video todavía se está mandando al TV.")
            STOPPED_BY_USER -> return Diagnosis("Lo cortaste vos", "El envío se cortó desde el celular.")
            REPLACED -> return Diagnosis("Se mandó otro video", "Este envío se cortó porque mandaste otro video.")
            PlaybackWatcher.OTHER_CONTENT -> return Diagnosis("El TV pasó a otra cosa", "Se usó el TV para otra cosa y Castly dejó de mandarle el video.")
        }
        if (phoneDroppedTheStream) return Diagnosis(
            "El Wi-Fi del celular se cortó",
            "El celular perdió el Wi-Fi un instante y se cortó el video que le mandaba al TV. Castly lo retoma solo, pero si se corta seguido " +
                "es el celular: algunos pierden el Wi-Fi con la pantalla apagada. Para confirmarlo, probá con la pantalla prendida (con el brillo bajo)."
        )
        if (result == PlaybackWatcher.LOST) return Diagnosis(
            "El TV dejó de contestar",
            "Puede que se haya apagado o desconectado del Wi-Fi. Fijate que siga prendido y conectado, y mandalo de nuevo."
        )
        return if (reachedPlaying) afterPlayingDiagnosis() else neverPlayedDiagnosis()
    }

    private fun prepareDiagnosis(error: String): Diagnosis = when {
        "DASH" in error -> Diagnosis("Formato que todavía no se puede mandar", "Esta fuente usa DASH, que Castly todavía no puede mandar al TV. Probá con otra fuente.")
        "DRM" in error -> Diagnosis("El video está protegido", "Esta fuente usa protección anticopia (DRM) y no se puede mandar al TV. Probá con otra fuente.")
        httpCode(error) in setOf(401, 403) -> Diagnosis(
            "La página no dejó bajar el video",
            "Puede que el enlace haya vencido. Volvé a darle play en la página y mandalo de nuevo; si sigue igual, probá con otra fuente."
        )
        httpCode(error) in setOf(404, 410) -> Diagnosis("El video ya no está", "La página ya no tiene ese video. Probá con otra fuente.")
        else -> Diagnosis(
            "No se pudo abrir el video",
            "La página no respondió como se esperaba ($error). Fijate que haya internet y probá de nuevo, o probá con otra fuente."
        )
    }

    private val convertHint: String
        get() = if (stream?.conversion?.mode == ConvertMode.ALL || !CastManager.canConvertFor(device.locationUrl)) ""
        else ", o volvé a mandarlo eligiendo «Convertir: Todo»"

    private fun neverPlayedDiagnosis(): Diagnosis {
        val gets = stats.connections.filter { it.method == "GET" }
        if (gets.isEmpty()) {
            val subnets = differentSubnets()
            return Diagnosis(
                "El TV no le pidió el video al celular",
                "El TV aceptó el envío pero nunca se conectó al celular para buscar el video. " +
                    (subnets ?: "Algunos TVs se traban así: si quedó con la pantalla negra o cargando, desenchufalo un momento, " +
                        "prendelo y mandalo de nuevo. Si sigue pasando, fijate que el celular y el TV estén en el mismo Wi-Fi " +
                        "(no en la red de invitados) y que el celular no esté usando datos móviles ni una VPN.")
            )
        }
        val bytes = gets.sumOf { it.bytes }
        if (bytes == 0L) {
            val error = stats.sourceErrors.firstOrNull()?.second
            // Si ya había video bajado mientras el TV seguía conectado, el que se fue fue el TV
            val videoReadyAt = stats.firstSegmentMs
            val tvLeftWithVideoReady = error == null && videoReadyAt >= 0 &&
                gets.any { it.durationMs < 0 || it.atMs + it.durationMs > videoReadyAt }
            return when {
                error != null && httpCode(error) in setOf(401, 403) -> Diagnosis(
                    "La página no entregó el video",
                    "El TV pidió el video pero la página no lo dejó bajar (HTTP ${httpCode(error)}). Puede que el enlace haya vencido: volvé a darle play en la página y mandalo de nuevo, o probá con otra fuente."
                )
                tvLeftWithVideoReady -> Diagnosis(
                    "El TV no pudo abrir el video",
                    "El TV pidió el video y cortó antes de recibirlo. Lo más probable es que no le sirva el formato de esta fuente: probá con otra opción$convertHint."
                )
                else -> Diagnosis(
                    "La página no entregó el video",
                    "El TV pidió el video pero la página no mandó nada a tiempo${error?.let { " ($it)" } ?: ""}. Probá de nuevo o con otra fuente."
                )
            }
        }
        val waiting = gets.sumOf { it.waitingSourceMs }
        val sending = gets.sumOf { it.sendingMs }
        return when {
            waiting > sending && waiting > SLOW_MS -> Diagnosis(
                "La página mandaba el video muy lento",
                "Al TV se le mandaron ${size(bytes)}, pero la página entregaba el video más despacio de lo que el TV necesita para arrancar. Probá con otra fuente."
            )
            sending > waiting && sending > SLOW_MS -> Diagnosis(
                "El video no le llegaba bien al TV",
                "El celular tenía el video pero el TV lo recibía muy despacio (en total se le mandaron ${size(bytes)}). Puede ser el Wi-Fi del TV: acercá el celular y el TV al router o conectá el TV por cable. Si así tampoco anda, el TV no puede con el formato de esta fuente: probá con otra opción$convertHint."
            )
            else -> Diagnosis(
                "El TV no pudo abrir el video",
                "Al TV se le mandaron ${size(bytes)} de video pero no lo pudo reproducir. Lo más probable es que no le sirva el formato de esta fuente: probá con otra opción$convertHint." +
                    if (stream?.kind == MediaStreamServer.Kind.HLS_FMP4) " Esta fuente manda el video como MP4 fragmentado, que muchos TVs no abren." else ""
            )
        }
    }

    private fun afterPlayingDiagnosis(): Diagnosis {
        val laterError = stats.lastLoss?.takeIf { it.first >= playingAtMs }?.second
        return when {
            laterError != null -> Diagnosis(
                "La página dejó de mandar el video",
                "Se vio un rato y después la página dejó de entregar el video ($laterError). Volvé a darle play en la página y mandalo de nuevo, o probá con otra fuente."
            )
            result == PlaybackWatcher.TV_ERROR -> Diagnosis(
                "El TV cortó por un error",
                "El TV empezó a reproducir pero después dio un error. Si pasa siempre en el mismo momento, probá con otra fuente."
            )
            else -> Diagnosis(
                "El TV dejó de reproducir",
                "Si no fue el final del video ni lo frenaste con el control del TV, probá mandarlo de nuevo."
            )
        }
    }

    /** Mensaje si el celular y el TV están en redes distintas (según sus IPs); null si no se sabe o es la misma. */
    private fun differentSubnets(): String? {
        val phone = streamUrl?.substringAfter("://")?.substringBefore(':') ?: return null
        val tv = device.address.takeIf { it.isNotBlank() } ?: return null
        fun prefix(ip: String) = ip.split('.').takeIf { it.size == 4 }?.take(3)?.joinToString(".")
        val (a, b) = prefix(phone) to prefix(tv)
        if (a == null || b == null || a == b) return null
        return "El celular ($phone) y el TV ($tv) parecen estar en redes distintas: conectalos al mismo Wi-Fi (no a la red de invitados)."
    }

    // ── Informe ──────────────────────────────────────────────────────────────

    /** El informe completo. [phone] son líneas con datos del celular y de la app (las arma quien tiene un Context). */
    fun toText(phone: List<String> = emptyList()): String = buildString {
        val diagnosis = diagnose()
        appendLine("Castly · informe de envío al TV")
        appendLine("Fecha: ${SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.ROOT).format(Date(startedAt))}")
        appendLine("Resultado: ${result ?: "en curso"}")
        appendLine("Diagnóstico: ${diagnosis.title}")
        appendLine()

        appendLine("TV: ${device.friendlyName} · ${listOf(device.manufacturer, device.modelName, device.modelNumber).filter { it.isNotBlank() }.joinToString(" ")} · ${device.address}")
        if (device.server.isNotBlank()) appendLine("Software del TV: ${device.server}")
        appendLine("Descripción: ${device.locationUrl}")
        val sink = protocolInfo
        if (sink == null) {
            appendLine("Formatos que dice aceptar: no contestó")
        } else {
            val (mimes, profiles) = summarizeSink(sink)
            appendLine("Formatos que dice aceptar: ${mimes.joinToString(", ").ifEmpty { "ninguno" }}")
            if (profiles.isNotEmpty()) {
                appendLine("Perfiles DLNA: ${profiles.take(MAX_PROFILES).joinToString(", ")}${if (profiles.size > MAX_PROFILES) " y ${profiles.size - MAX_PROFILES} más" else ""}")
            }
        }
        val userAgents = stats.connections.mapNotNull { it.userAgent }.distinct()
        if (userAgents.isNotEmpty()) appendLine("El TV se presenta como: ${userAgents.joinToString(" | ")}")
        appendLine()

        phone.forEach { appendLine(it) }
        if (phone.isNotEmpty()) appendLine()

        appendLine("Video: ${video.title ?: "(sin título)"}")
        video.pageUrl?.let { appendLine("Página: ${shorten(it)}") }
        video.sourceFrame?.takeIf { it != video.pageUrl }?.let { appendLine("Reproductor: ${shorten(it)}") }
        appendLine("URL detectada (${video.type.name}): ${shorten(video.url)}")
        stream?.let { appendStream(it) }
        streamUrl?.let { appendLine("Para el TV: $it") }
        appendLine()

        appendLine("Pasos:")
        events.forEach { appendLine(it) }
        skippedEvents.get().takeIf { it > 0 }?.let { appendLine("(y $it pasos más)") }
        appendLine()

        appendLine("Pedidos del TV al celular: ${stats.totalConnections}")
        stats.connections.forEach { c ->
            val parts = listOfNotNull(
                c.range?.let { "Range $it" },
                "${size(c.bytes)} en ${c.durationMs.takeIf { it >= 0 }?.let(::seconds) ?: "curso"}",
                c.firstByteMs.takeIf { it >= 0 }?.let { "1er byte a los ${seconds(it)}" },
                "esperando a la página ${seconds(c.waitingSourceMs)}",
                "mandando ${seconds(c.sendingMs)}",
                c.firstMegabyteSendingMs.takeIf { it >= 0 }?.let { "1er MB mandado en ${seconds(it)}" },
                c.end
            )
            appendLine("#${c.number} +${seconds(c.atMs)} ${c.method}: ${parts.joinToString(" · ")}")
        }
        (stats.totalConnections - stats.connections.size).takeIf { it > 0 }?.let { appendLine("(y $it pedidos más)") }
        appendLine()

        val source = listOfNotNull(
            "${stats.segmentsLoaded} segmentos bajados (${size(stats.segmentBytesLoaded)})",
            stats.sourceKbps?.let { "a ${mbps(it)}" },
            stats.slowestSegmentMs.takeIf { it > 0 }?.let { "el más lento ${seconds(it)}" },
            stats.firstSegmentMs.takeIf { it >= 0 }?.let { "el 1ro a los ${seconds(it)}" },
            "${stats.segmentsDropped} perdidos"
        )
        appendLine("Desde la página: ${source.joinToString(" · ")}")
        if (stats.totalSourceErrors > 0) {
            appendLine("Errores de la página: ${stats.totalSourceErrors}")
            stats.sourceErrors.forEach { (at, message) -> appendLine("+${seconds(at)} ${shorten(message)}") }
            stats.lastLoss?.takeIf { it !in stats.sourceErrors }?.let { (at, message) ->
                appendLine("Último video perdido: +${seconds(at)} ${shorten(message)}")
            }
        }
    }

    private fun StringBuilder.appendStream(session: MediaStreamServer.Session) {
        val hls = session.hls
        val playlist = hls?.playlist
        val line = mutableListOf(describeKind(session))
        if (playlist != null) {
            line += if (playlist.isLive) "en vivo" else "VOD de ${clockTime((playlist.totalDurationSec * 1000).toLong())}"
            line += "${playlist.segments.size} segmentos de ${playlist.targetDurationSec.toInt()} s"
            playlist.segments.firstNotNullOfOrNull { it.key?.method }?.let { line += "encriptado $it" }
            playlist.segments.count { it.discontinuity }.takeIf { it > 0 }?.let { line += "$it discontinuidades" }
        }
        hls?.variant?.let { v ->
            line += listOfNotNull(v.height?.let { "${it}p" }, v.bandwidth.takeIf { it > 0 }?.let { mbps(it / 1000) }, v.codecs).joinToString(" ")
            if (v.separateAudio) line += if (hls.audio != null) "audio aparte (mezclado en el celular)" else "audio aparte (sin sonido en el TV)"
        }
        if (hls?.remux == true && hls.variant == null && hls.audio != null) line += "video y audio separados (mezclados en el celular)"
        else if (hls?.remux == true && hls.playlist.isFragmentedMp4) line += "fMP4 pasado a MPEG-TS"
        session.subtitles?.let { line += "con subtítulos (${it.language ?: "?"})" }
        appendLine("Se manda como: ${line.filter { it.isNotBlank() }.joinToString(" · ")}")
        if (hls != null) appendLine("Playlist: ${shorten(hls.mediaPlaylistUrl)}")
        session.contentType?.let { appendLine("Content-Type: $it") }
    }

    companion object {
        const val STOPPED_BY_USER = "Lo cortaste desde el celular."
        const val REPLACED = "Se mandó otro video."
        private val QUIET_ENDINGS = setOf(STOPPED_BY_USER, REPLACED, PlaybackWatcher.STOPPED_ON_TV, PlaybackWatcher.OTHER_CONTENT)

        private const val MAX_EVENTS = 60
        private const val MAX_PROFILES = 40
        private const val MAX_URL = 220
        /** Con más de esto esperando a la página (o trabado mandándole al TV) antes de arrancar, no es el formato. */
        private const val SLOW_MS = 3_000L

        /** Tipos MIME y perfiles DLNA (DLNA.ORG_PN) del Sink de GetProtocolInfo, sin repetir. */
        internal fun summarizeSink(sink: String): Pair<List<String>, List<String>> {
            val entries = sink.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val mimes = entries.mapNotNull { it.split(':').getOrNull(2)?.takeIf { m -> m.isNotBlank() } }.distinct()
            val profiles = entries.mapNotNull { Regex("""DLNA\.ORG_PN=([^;:]+)""").find(it)?.groupValues?.get(1) }.distinct()
            return mimes to profiles
        }

        private fun httpCode(message: String): Int? = Regex("""HTTP (\d{3})""").find(message)?.groupValues?.get(1)?.toIntOrNull()

        private fun describeKind(session: MediaStreamServer.Session) = when (session.kind) {
            MediaStreamServer.Kind.HLS_TS -> "HLS convertido a MPEG-TS continuo"
            MediaStreamServer.Kind.HLS_FMP4 -> "HLS fMP4 convertido a MP4 fragmentado continuo"
            MediaStreamServer.Kind.CONVERTED_FILE -> "Archivo convertido en el celular a MPEG-TS continuo"
            MediaStreamServer.Kind.PROGRESSIVE -> "MP4 por el celular (proxy con Range)"
            MediaStreamServer.Kind.LOCAL_FILE -> "Archivo local del teléfono (con Range)"
            MediaStreamServer.Kind.WEBSOCKET_TS -> "MPEG-TS de un WebSocket reenviado como TS continuo"
            MediaStreamServer.Kind.SCREEN_MIRROR -> "Pantalla del teléfono en vivo (H.264 en MPEG-TS)"
        }

        private fun shorten(text: String) = if (text.length <= MAX_URL) text else text.take(MAX_URL) + "…"

        private fun seconds(ms: Long) = String.format(Locale.ROOT, "%.1f s", ms / 1000.0)

        private fun mbps(kbps: Long) = String.format(Locale.ROOT, "%.1f Mbps", kbps / 1000.0)

        private fun size(bytes: Long) = when {
            bytes >= StreamStats.MEGABYTE -> String.format(Locale.ROOT, "%.1f MB", bytes.toDouble() / StreamStats.MEGABYTE)
            bytes >= 1024 -> "${bytes / 1024} KB"
            else -> "$bytes B"
        }

        private fun clockTime(ms: Long): String {
            val total = ms / 1000
            return String.format(Locale.ROOT, "%d:%02d:%02d", total / 3600, (total % 3600) / 60, total % 60)
        }
    }
}
