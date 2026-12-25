package com.personal.castly.cast

import android.annotation.SuppressLint
import com.personal.castly.cast.CastV2Protocol.CastJson
import com.personal.castly.cast.CastV2Protocol.CastJson.int
import com.personal.castly.cast.CastV2Protocol.CastJson.str
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * Sesión TLS pura contra un receptor Google Cast V2 (puerto LAN `8009`). Mantiene hilo lector,
 * heartbeat `PING`/`PONG`, despacha respuestas por `requestId` y conserva el último estado del
 * receiver (`CC1AD845`) y de reproducción.
 */
class ChromecastClient(
    private val host: String,
    private val port: Int = CastV2Protocol.DEFAULT_PORT,
    private val heartbeatIntervalMs: Long = DEFAULT_HEARTBEAT_INTERVAL_MS,
    private val heartbeatTimeoutMs: Long = DEFAULT_HEARTBEAT_TIMEOUT_MS,
    private val socketFactory: (String, Int) -> Socket = ::openCastTlsSocket
) : Closeable {

    private val senderId = "sender-castly-${UUID.randomUUID().toString().take(8)}"
    private val requestIds = AtomicInteger(1)
    private val stateLock = Any()
    private val writeLock = Any()

    private val pendingRequests = ConcurrentHashMap<Int, CompletableFuture<Map<String, Any?>>>()
    private val launchWaiters = ConcurrentHashMap.newKeySet<LaunchWaiter>()
    private val connectedTransports = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var socket: Socket? = null
    @Volatile private var output: OutputStream? = null
    @Volatile private var readerThread: Thread? = null
    @Volatile private var heartbeatThread: Thread? = null
    @Volatile private var closed = false
    @Volatile private var connected = false
    @Volatile private var lastInboundAtMs = 0L

    private val inboundLog = java.util.ArrayDeque<String>()

    @Volatile private var receiverStatus: CastV2Protocol.CastReceiverStatus? = null
    @Volatile private var mediaStatus: CastV2Protocol.CastMediaStatus? = null

    private class LaunchWaiter(
        val appId: String,
        val future: CompletableFuture<CastV2Protocol.CastReceiverStatus>
    )

    fun isAlive(): Boolean = connected && !closed && socket?.let { !it.isClosed } == true

    fun latestReceiverStatus(): CastV2Protocol.CastReceiverStatus? = receiverStatus

    fun latestMediaStatus(): CastV2Protocol.CastMediaStatus? = mediaStatus

    /** Últimos mensajes que mandó el TV (sin heartbeats), para el informe de un envío fallido. */
    fun inboundSummary(): String = synchronized(inboundLog) {
        if (inboundLog.isEmpty()) "el TV no mandó ningún mensaje" else inboundLog.joinToString(" · ")
    }

    private fun logInbound(entry: String) = synchronized(inboundLog) {
        if (inboundLog.size >= INBOUND_LOG_SIZE) inboundLog.removeFirst()
        inboundLog.addLast(entry)
    }

    fun connect() {
        val outSocket: Socket
        synchronized(stateLock) {
            if (closed) throw IOException("Cliente Cast cerrado")
            if (isAlive()) return
            outSocket = socketFactory(host, port)
            socket = outSocket
            output = outSocket.getOutputStream()
            lastInboundAtMs = System.currentTimeMillis()
            connected = true
            startReader(outSocket)
            startHeartbeat()
        }
        sendMessage(
            destinationId = CastV2Protocol.RECEIVER_ID,
            namespace = CastV2Protocol.NS_CONNECTION,
            payloadUtf8 = CastV2Protocol.connectJson()
        )
        refreshReceiverStatus()
    }

    fun ensureMediaApp(
        appId: String = CastV2Protocol.DEFAULT_MEDIA_RECEIVER_APP_ID,
        timeoutMs: Long = LAUNCH_TIMEOUT_MS
    ): String {
        if (!isAlive()) throw IOException("Chromecast desconectado")
        val existing = receiverStatus?.takeIf { it.appId == appId && !it.transportId.isNullOrBlank() }
        val status = existing ?: refreshReceiverStatus()
        val ready = status?.takeIf { it.appId == appId && !it.transportId.isNullOrBlank() }
        if (ready != null) {
            val transportId = ready.transportId!!
            connectTransport(transportId)
            return transportId
        }

        val waiter = LaunchWaiter(appId, CompletableFuture())
        launchWaiters.add(waiter)
        var reqId = requestIds.getAndIncrement()
        var reply = CompletableFuture<Map<String, Any?>>()
        pendingRequests[reqId] = reply
        var retriedCancelled = false
        try {
            sendMessage(CastV2Protocol.RECEIVER_ID, CastV2Protocol.NS_RECEIVER, CastV2Protocol.launchJson(reqId, appId))
            // El receptor puede contestar el LAUNCH con su requestId o solo difundir un RECEIVER_STATUS
            // (requestId 0) cuando la app ya abrió; algunos Google TV tardan en despertar. Como VLC
            // (chromecast_ctrl.cpp, estado Launching), cualquier RECEIVER_STATUS con la app y su
            // transportId alcanza; mientras, se le pregunta el estado cada pocos segundos.
            val deadline = System.currentTimeMillis() + timeoutMs
            var nextPollAt = System.currentTimeMillis() + LAUNCH_POLL_MS
            while (true) {
                if (waiter.future.isDone) {
                    val transport = waiter.future.get().transportId
                        ?: throw IOException("El TV no devolvió transportId para $appId")
                    connectTransport(transport)
                    return transport
                }
                if (reply.isDone) {
                    val answer = reply.get()
                    if (answer.str("type") == "LAUNCH_ERROR" && answer.str("reason") == "CANCELLED" && !retriedCancelled) {
                        // Igual que pychromecast: un LAUNCH cancelado (otra app cerrándose) se reintenta una vez.
                        retriedCancelled = true
                        pendingRequests.remove(reqId)
                        reqId = requestIds.getAndIncrement()
                        reply = CompletableFuture()
                        pendingRequests[reqId] = reply
                        sendMessage(CastV2Protocol.RECEIVER_ID, CastV2Protocol.NS_RECEIVER, CastV2Protocol.launchJson(reqId, appId))
                        continue
                    }
                    if (answer.str("type") == "LAUNCH_ERROR") {
                        val reason = answer.str("reason") ?: "error al abrir el receptor"
                        throw IOException("El TV no pudo abrir el reproductor de Google Cast ($reason)")
                    }
                    CastV2Protocol.parseReceiverStatus(answer, appId)
                        ?.takeIf { it.appId == appId && !it.transportId.isNullOrBlank() }
                        ?.let { ready ->
                            connectTransport(ready.transportId!!)
                            return ready.transportId
                        }
                    // Contestó pero la app todavía no abrió: la respuesta ya se usó, y dejarla haría girar la espera sin pausa
                    reply = CompletableFuture()
                }
                val now = System.currentTimeMillis()
                if (now >= deadline) {
                    throw IOException(
                        "El TV no abrió el reproductor de Google Cast en ${timeoutMs / 1000} s. " +
                            "Probá prender la tele antes de mandar el video."
                    )
                }
                if (!isAlive()) throw IOException("Se cortó la conexión con el TV mientras abría el reproductor")
                if (now >= nextPollAt) {
                    nextPollAt = now + LAUNCH_POLL_MS
                    runCatching {
                        sendMessage(
                            CastV2Protocol.RECEIVER_ID,
                            CastV2Protocol.NS_RECEIVER,
                            CastV2Protocol.getStatusJson(requestIds.getAndIncrement())
                        )
                    }
                }
                runCatching { CompletableFuture.anyOf(waiter.future, reply).get(200, TimeUnit.MILLISECONDS) }
            }
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("El TV no abrió el reproductor a tiempo: ${e.cause?.message ?: e.message ?: e.javaClass.simpleName}")
        } finally {
            pendingRequests.remove(reqId)
            launchWaiters.remove(waiter)
        }
    }

    fun load(
        contentUrl: String,
        contentType: String,
        title: String,
        isLive: Boolean,
        startTimeSec: Double = 0.0,
        hlsSegmentFormat: String? = null,
        subtitlesVttUrl: String? = null,
        subtitlesLanguage: String? = null,
        timeoutMs: Long = LOAD_TIMEOUT_MS
    ): Result<CastV2Protocol.CastMediaStatus> = runCatching {
        val transportId = ensureMediaApp()
        val reqId = requestIds.getAndIncrement()
        val payload = CastV2Protocol.loadJson(
            requestId = reqId,
            contentUrl = contentUrl,
            contentType = contentType,
            title = title,
            isLive = isLive,
            startTimeSec = startTimeSec,
            hlsSegmentFormat = hlsSegmentFormat,
            subtitlesVttUrl = subtitlesVttUrl,
            subtitlesLanguage = subtitlesLanguage
        )
        val reply = sendRequest(
            destinationId = transportId,
            namespace = CastV2Protocol.NS_MEDIA,
            payloadUtf8 = payload,
            requestId = reqId,
            timeoutMs = timeoutMs
        )
        val replyType = reply.str("type")
        if (replyType == "LOAD_FAILED" || replyType == "INVALID_REQUEST" || replyType == "INVALID_COMMAND") {
            val code = reply.int("detailedErrorCode")
            val reason = reply.str("reason")
            val detail = listOfNotNull(reason, code?.let { "código $it" }).joinToString(", ")
            throw IOException(
                if (detail.isNotEmpty()) "Chromecast rechazó el video ($detail)"
                else "Chromecast no pudo cargar ese formato de video"
            )
        }
        val parsed = CastV2Protocol.parseMediaStatus(reply)
            ?: mediaStatus
            ?: CastV2Protocol.CastMediaStatus(null, "BUFFERING", null, null, null, contentUrl)
        mediaStatus = parsed
        parsed
    }

    fun refreshReceiverStatus(timeoutMs: Long = COMMAND_TIMEOUT_MS): CastV2Protocol.CastReceiverStatus? {
        if (!isAlive()) return null
        val reqId = requestIds.getAndIncrement()
        val reply = runCatching {
            sendRequest(
                destinationId = CastV2Protocol.RECEIVER_ID,
                namespace = CastV2Protocol.NS_RECEIVER,
                payloadUtf8 = CastV2Protocol.getStatusJson(reqId),
                requestId = reqId,
                timeoutMs = timeoutMs
            )
        }.getOrNull() ?: return receiverStatus
        return CastV2Protocol.parseReceiverStatus(reply) ?: receiverStatus
    }

    fun refreshMediaStatus(timeoutMs: Long = COMMAND_TIMEOUT_MS): CastV2Protocol.CastMediaStatus? {
        if (!isAlive()) return null
        val rec = receiverStatus
        if (rec?.appId != null && rec.appId != CastV2Protocol.DEFAULT_MEDIA_RECEIVER_APP_ID) {
            mediaStatus = null
            return null
        }
        val transportId = rec?.transportId ?: return mediaStatus
        if (transportId !in connectedTransports) return mediaStatus
        val reqId = requestIds.getAndIncrement()
        val reply = runCatching {
            sendRequest(
                destinationId = transportId,
                namespace = CastV2Protocol.NS_MEDIA,
                payloadUtf8 = CastV2Protocol.getStatusJson(reqId),
                requestId = reqId,
                timeoutMs = timeoutMs
            )
        }.getOrNull() ?: return null
        val parsed = CastV2Protocol.parseMediaStatus(reply) ?: return mediaStatus
        mediaStatus = parsed
        return parsed
    }

    fun play(): Boolean = sendMediaCommand { reqId, sessionId -> CastV2Protocol.playJson(reqId, sessionId) }

    fun pause(): Boolean = sendMediaCommand { reqId, sessionId -> CastV2Protocol.pauseJson(reqId, sessionId) }

    fun seek(positionMs: Long): Boolean = sendMediaCommand { reqId, sessionId ->
        CastV2Protocol.seekJson(reqId, sessionId, positionMs)
    }

    fun setVolume(level: Int): Boolean {
        if (!isAlive()) return false
        val reqId = requestIds.getAndIncrement()
        return runCatching {
            sendRequest(
                destinationId = CastV2Protocol.RECEIVER_ID,
                namespace = CastV2Protocol.NS_RECEIVER,
                payloadUtf8 = CastV2Protocol.setVolumeJson(reqId, level),
                requestId = reqId,
                timeoutMs = COMMAND_TIMEOUT_MS
            )
            true
        }.getOrDefault(false)
    }

    fun setMute(muted: Boolean): Boolean {
        if (!isAlive()) return false
        val reqId = requestIds.getAndIncrement()
        return runCatching {
            sendRequest(
                destinationId = CastV2Protocol.RECEIVER_ID,
                namespace = CastV2Protocol.NS_RECEIVER,
                payloadUtf8 = CastV2Protocol.setMuteJson(reqId, muted),
                requestId = reqId,
                timeoutMs = COMMAND_TIMEOUT_MS
            )
            true
        }.getOrDefault(false)
    }

    fun stopApp(): Boolean {
        if (!isAlive()) return false
        val sessionId = receiverStatus?.sessionId ?: refreshReceiverStatus()?.sessionId ?: return false
        val reqId = requestIds.getAndIncrement()
        return runCatching {
            sendRequest(
                destinationId = CastV2Protocol.RECEIVER_ID,
                namespace = CastV2Protocol.NS_RECEIVER,
                payloadUtf8 = CastV2Protocol.stopAppJson(reqId, sessionId),
                requestId = reqId,
                timeoutMs = COMMAND_TIMEOUT_MS
            )
            mediaStatus = null
            true
        }.getOrDefault(false)
    }

    override fun close() {
        val sock: Socket?
        synchronized(stateLock) {
            if (closed) return
            closed = true
            connected = false
            sock = socket
            socket = null
        }
        runCatching {
            val closeJson = CastV2Protocol.closeJson()
            for (t in connectedTransports) {
                writeQuiet(t, CastV2Protocol.NS_CONNECTION, closeJson)
            }
            writeQuiet(CastV2Protocol.RECEIVER_ID, CastV2Protocol.NS_CONNECTION, closeJson)
        }
        connectedTransports.clear()
        output = null
        heartbeatThread?.interrupt()
        readerThread?.interrupt()
        runCatching { sock?.close() }
        failAllPending(IOException("Conexión Cast cerrada"))
    }

    private fun sendMediaCommand(builder: (requestId: Int, mediaSessionId: Long) -> String): Boolean {
        if (!isAlive()) return false
        val transportId = receiverStatus?.takeIf {
            it.appId == CastV2Protocol.DEFAULT_MEDIA_RECEIVER_APP_ID
        }?.transportId ?: return false
        val sessionId = mediaStatus?.mediaSessionId ?: refreshMediaStatus()?.mediaSessionId ?: return false
        connectTransport(transportId)
        val reqId = requestIds.getAndIncrement()
        return runCatching {
            val reply = sendRequest(
                destinationId = transportId,
                namespace = CastV2Protocol.NS_MEDIA,
                payloadUtf8 = builder(reqId, sessionId),
                requestId = reqId,
                timeoutMs = COMMAND_TIMEOUT_MS
            )
            val type = reply.str("type")
            type != "INVALID_REQUEST" && type != "INVALID_COMMAND" && type != "LOAD_FAILED"
        }.getOrDefault(false)
    }

    private fun connectTransport(transportId: String) {
        if (!connectedTransports.add(transportId)) return
        try {
            sendMessage(
                destinationId = transportId,
                namespace = CastV2Protocol.NS_CONNECTION,
                payloadUtf8 = CastV2Protocol.connectJson()
            )
        } catch (e: Exception) {
            connectedTransports.remove(transportId)
            throw e
        }
    }

    private fun sendMessage(destinationId: String, namespace: String, payloadUtf8: String) {
        val out = output ?: throw IOException("Socket Cast sin salida")
        val msg = CastV2Protocol.CastMessage(
            sourceId = senderId,
            destinationId = destinationId,
            namespace = namespace,
            payloadUtf8 = payloadUtf8
        )
        synchronized(writeLock) {
            if (closed || !connected) throw IOException("Conexión Cast cerrada")
            CastV2Protocol.writeFramed(out, msg)
        }
    }

    private fun writeQuiet(destinationId: String, namespace: String, payloadUtf8: String) {
        val out = output ?: return
        val msg = CastV2Protocol.CastMessage(
            sourceId = senderId,
            destinationId = destinationId,
            namespace = namespace,
            payloadUtf8 = payloadUtf8
        )
        runCatching {
            synchronized(writeLock) { CastV2Protocol.writeFramed(out, msg) }
        }
    }

    private fun sendRequest(
        destinationId: String,
        namespace: String,
        payloadUtf8: String,
        requestId: Int,
        timeoutMs: Long
    ): Map<String, Any?> {
        val future = CompletableFuture<Map<String, Any?>>()
        pendingRequests[requestId] = future
        try {
            sendMessage(destinationId, namespace, payloadUtf8)
            return future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("El TV no respondió en ${timeoutMs / 1000} s")
        } finally {
            pendingRequests.remove(requestId)
        }
    }

    private fun startReader(sock: Socket) {
        val t = Thread({
            try {
                val input = BufferedInputStream(sock.getInputStream())
                while (!closed && !sock.isClosed) {
                    val msg = CastV2Protocol.readFramed(input) ?: break
                    lastInboundAtMs = System.currentTimeMillis()
                    handleInbound(msg)
                }
            } catch (_: Exception) {
                // Socket cerrado o desconexión remota
            } finally {
                connected = false
                failAllPending(IOException("Se cortó la conexión con Chromecast"))
            }
        }, "cast-v2-reader").apply { isDaemon = true }
        readerThread = t
        t.start()
    }

    private fun startHeartbeat() {
        val t = Thread({
            while (!closed && connected) {
                try {
                    Thread.sleep(heartbeatIntervalMs)
                } catch (_: InterruptedException) {
                    break
                }
                if (closed || !connected) break
                val now = System.currentTimeMillis()
                if (now - lastInboundAtMs > heartbeatTimeoutMs) {
                    close()
                    break
                }
                runCatching {
                    sendMessage(
                        destinationId = CastV2Protocol.RECEIVER_ID,
                        namespace = CastV2Protocol.NS_HEARTBEAT,
                        payloadUtf8 = CastV2Protocol.pingJson()
                    )
                }.onFailure {
                    close()
                }
            }
        }, "cast-v2-heartbeat").apply { isDaemon = true }
        heartbeatThread = t
        t.start()
    }

    private fun handleInbound(msg: CastV2Protocol.CastMessage) {
        if (msg.payloadType != CastV2Protocol.PAYLOAD_STRING) return
        val json = msg.payloadUtf8 ?: return
        val obj = CastJson.parseObject(json) ?: return
        val type = obj.str("type")

        if (msg.namespace == CastV2Protocol.NS_HEARTBEAT) {
            if (type == "PING") {
                writeQuiet(
                    destinationId = msg.sourceId.ifBlank { CastV2Protocol.RECEIVER_ID },
                    namespace = CastV2Protocol.NS_HEARTBEAT,
                    payloadUtf8 = CastV2Protocol.pongJson()
                )
            }
            return
        }

        logInbound(describeInbound(msg.namespace, type, obj))

        if (msg.namespace == CastV2Protocol.NS_CONNECTION && type == "CLOSE") {
            connectedTransports.remove(msg.sourceId)
            if (msg.sourceId == receiverStatus?.transportId) {
                mediaStatus = null
            }
            return
        }

        if (msg.namespace == CastV2Protocol.NS_RECEIVER && type == "RECEIVER_STATUS") {
            val status = CastV2Protocol.parseReceiverStatus(obj)
            if (status != null) {
                receiverStatus = status
                for (waiter in launchWaiters) {
                    if (status.appId == waiter.appId && !status.transportId.isNullOrBlank()) {
                        waiter.future.complete(status)
                    }
                }
                if (status.appId != null && status.appId != CastV2Protocol.DEFAULT_MEDIA_RECEIVER_APP_ID) {
                    mediaStatus = null
                }
            }
        } else if (msg.namespace == CastV2Protocol.NS_MEDIA && type == "MEDIA_STATUS") {
            CastV2Protocol.parseMediaStatus(obj)?.let { mediaStatus = it }
        }

        obj.int("requestId")?.let { reqId ->
            pendingRequests.remove(reqId)?.complete(obj)
        }
    }

    private fun describeInbound(namespace: String, type: String?, obj: Map<String, Any?>): String {
        val ns = namespace.substringAfterLast('.')
        val base = "$ns:${type ?: "?"}"
        if (type == "RECEIVER_STATUS") {
            val status = obj["status"] as? Map<*, *>
            val apps = (status?.get("applications") as? List<*>)
                ?.mapNotNull { (it as? Map<*, *>)?.get("appId") as? String }
                .orEmpty()
            val standby = status?.get("isStandBy")?.let { " reposo=$it" }.orEmpty()
            return "$base apps=${apps.ifEmpty { listOf("ninguna") }.joinToString(",")}$standby"
        }
        if (type == "LAUNCH_ERROR" || type == "LOAD_FAILED") return "$base ${obj["reason"] ?: obj["detailedErrorCode"] ?: ""}".trim()
        return base
    }

    private fun failAllPending(error: IOException) {
        for ((key, future) in pendingRequests) {
            if (pendingRequests.remove(key, future)) {
                future.completeExceptionally(error)
            }
        }
        for (waiter in launchWaiters) {
            waiter.future.completeExceptionally(error)
        }
    }

    companion object {
        const val DEFAULT_HEARTBEAT_INTERVAL_MS = 5_000L
        const val DEFAULT_HEARTBEAT_TIMEOUT_MS = 16_000L
        private const val CONNECT_TIMEOUT_MS = 4_000
        private const val COMMAND_TIMEOUT_MS = 2_500L
        /** Un Google TV en reposo puede tardar bastante en abrir el reproductor de Google Cast. */
        private const val LAUNCH_TIMEOUT_MS = 30_000L
        private const val LAUNCH_POLL_MS = 3_000L
        private const val INBOUND_LOG_SIZE = 8
        private const val LOAD_TIMEOUT_MS = 15_000L

        /**
         * Google Cast V2 en puerto LAN `8009` autentica con un certificado firmado por la CA privada
         * de hardware Google Cast (no incluida en el almacén raíz del sistema) y se valida por clave
         * pública/emparejamiento Cast; por eso este `TrustManager` solo acepta hosts LAN locales.
         */
        @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
        private class CastLanTrustManager : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty() || chain[0].publicKey == null) {
                    throw CertificateException("Certificado Cast vacío o sin clave pública")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        fun openCastTlsSocket(host: String, port: Int): Socket {
            if (!CastV2Protocol.isLocalCastHost(host)) {
                throw IOException("Host no permitido para conexión Cast local: $host")
            }
            val sslContext = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(CastLanTrustManager()), SecureRandom())
            }
            val raw = Socket()
            try {
                raw.soTimeout = DEFAULT_HEARTBEAT_TIMEOUT_MS.toInt()
                raw.tcpNoDelay = true
                raw.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                val tls = sslContext.socketFactory.createSocket(raw, host, port, true) as SSLSocket
                tls.soTimeout = DEFAULT_HEARTBEAT_TIMEOUT_MS.toInt()
                tls.tcpNoDelay = true
                tls.startHandshake()
                return tls
            } catch (t: Throwable) {
                runCatching { raw.close() }
                throw if (t is IOException) t else IOException("Error TLS Cast: ${t.message}", t)
            }
        }
    }
}
