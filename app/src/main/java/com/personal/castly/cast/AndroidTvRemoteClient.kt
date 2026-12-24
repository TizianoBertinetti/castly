package com.personal.castly.cast

import android.annotation.SuppressLint
import com.personal.castly.cast.AndroidTvRemoteProtocol.RemoteEvent
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** Certificado de cliente con el que Castly se presenta ante el TV (el mismo para emparejar y controlar). */
class AndroidTvIdentity(val keyManagers: Array<KeyManager>, val certificate: X509Certificate) {
    val publicKey: RSAPublicKey get() = certificate.publicKey as RSAPublicKey
}

/** El código escrito no es el que muestra la tele (o la tele lo rechazó). */
class AndroidTvBadCodeException : IOException("El código no coincide con el que muestra la tele.")

/** La tele cortó o rechazó el emparejamiento: el mensaje ya está listo para mostrar. */
class AndroidTvRejectedException(message: String) : IOException(message)

/** Datos con los que Castly se presenta en la sesión de control (los muestra el TV en "Dispositivos"). */
data class AndroidTvClientInfo(
    val model: String,
    val vendor: String,
    val appVersion: String,
    val packageName: String
)

internal object AndroidTvTls {
    private const val CONNECT_TIMEOUT_MS = 4_000

    /**
     * El TV usa un certificado autofirmado: en el emparejamiento se acepta el que venga (solo en la LAN)
     * y se guarda su huella; en las sesiones siguientes se exige esa misma huella ([pinnedSha256]).
     */
    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    class TvTrustManager(private val pinnedSha256: String?) : X509TrustManager {
        @Volatile var serverCertificate: X509Certificate? = null
            private set

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val leaf = chain?.firstOrNull() ?: throw CertificateException("El TV no mandó certificado")
            if (leaf.publicKey !is RSAPublicKey) throw CertificateException("Certificado del TV sin clave RSA")
            if (pinnedSha256 != null && AndroidTvRemoteProtocol.fingerprint(leaf.encoded) != pinnedSha256) {
                throw CertificateException("El certificado de la tele cambió: hay que emparejar de nuevo")
            }
            serverCertificate = leaf
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    fun open(
        host: String,
        port: Int,
        identity: AndroidTvIdentity,
        pinnedSha256: String?,
        readTimeoutMs: Int
    ): Pair<SSLSocket, X509Certificate> {
        if (!CastV2Protocol.isLocalCastHost(host)) throw IOException("La tele no está en la red local: $host")
        val trust = TvTrustManager(pinnedSha256)
        val ctx = SSLContext.getInstance("TLS").apply {
            init(identity.keyManagers, arrayOf(trust), SecureRandom())
        }
        val raw = Socket()
        try {
            raw.tcpNoDelay = true
            raw.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            val tls = ctx.socketFactory.createSocket(raw, host, port, true) as SSLSocket
            tls.soTimeout = readTimeoutMs
            tls.startHandshake()
            val cert = trust.serverCertificate ?: throw IOException("El TV no mandó certificado")
            return tls to cert
        } catch (t: Throwable) {
            runCatching { raw.close() }
            throw if (t is IOException) t else IOException("Error TLS con la tele: ${t.message}", t)
        }
    }

    /** ¿Responde el control remoto de Android TV / Google TV en este host? (solo TCP, sin TLS). */
    fun isReachable(host: String, port: Int = AndroidTvRemoteProtocol.REMOTE_PORT, timeoutMs: Int = 700): Boolean {
        if (!CastV2Protocol.isLocalCastHost(host)) return false
        return runCatching {
            Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) }
            true
        }.getOrDefault(false)
    }
}

/**
 * Emparejamiento en dos pasos: [start] hace que la tele muestre un código de 6 caracteres y [finish] lo
 * confirma. Devuelve la huella del certificado de la tele para fijarla en las sesiones de control.
 * Bloqueante: llamar desde un hilo de IO.
 */
class AndroidTvPairing(
    private val host: String,
    private val identity: AndroidTvIdentity,
    private val port: Int = AndroidTvRemoteProtocol.PAIRING_PORT
) : Closeable {
    private var socket: SSLSocket? = null
    private var serverCert: X509Certificate? = null

    fun start(clientName: String) {
        val (sock, cert) = AndroidTvTls.open(host, port, identity, pinnedSha256 = null, readTimeoutMs = 10_000)
        socket = sock
        serverCert = cert
        exchange(AndroidTvRemoteProtocol.pairingRequest(clientName))
        exchange(AndroidTvRemoteProtocol.pairingOptions())
        exchange(AndroidTvRemoteProtocol.pairingConfiguration())
    }

    fun finish(code: String): String {
        val cert = serverCert ?: throw IOException("El emparejamiento no empezó")
        val secret = AndroidTvRemoteProtocol.computeSecret(identity.publicKey, cert.publicKey as RSAPublicKey, code)
            ?: throw AndroidTvBadCodeException()
        exchange(AndroidTvRemoteProtocol.pairingSecret(secret))
        return AndroidTvRemoteProtocol.fingerprint(cert.encoded)
    }

    private fun exchange(payload: ByteArray) {
        val sock = socket ?: throw IOException("Sin conexión con la tele")
        AndroidTvRemoteProtocol.writeFramed(sock.outputStream, payload)
        val reply = AndroidTvRemoteProtocol.readFramed(sock.inputStream)
            ?: throw IOException("La tele cortó el emparejamiento")
        val parsed = AndroidTvRemoteProtocol.parsePairingReply(reply)
        if (parsed.status == AndroidTvRemoteProtocol.STATUS_BAD_SECRET) {
            throw AndroidTvRejectedException("La tele rechazó el código. Tocá Emparejar para recibir uno nuevo.")
        }
        if (!parsed.ok) throw AndroidTvRejectedException("La tele rechazó el emparejamiento (estado ${parsed.status}).")
    }

    override fun close() {
        runCatching { socket?.close() }
        socket = null
    }
}

/**
 * Sesión de control abierta contra la tele: responde sola al saludo y a los pings y deja mandar teclas.
 * [onEvent] recibe encendido/volumen; [onClosed] se llama una vez cuando la conexión se cae o se cierra.
 */
class AndroidTvRemoteSession(
    private val host: String,
    private val identity: AndroidTvIdentity,
    private val pinnedSha256: String,
    private val clientInfo: AndroidTvClientInfo,
    private val onEvent: (RemoteEvent) -> Unit,
    private val onClosed: (Throwable?) -> Unit,
    private val port: Int = AndroidTvRemoteProtocol.REMOTE_PORT
) : Closeable {
    private val writeLock = Any()
    @Volatile private var socket: SSLSocket? = null
    private val closedFlag = java.util.concurrent.atomic.AtomicBoolean(false)
    private val closed: Boolean get() = closedFlag.get()

    fun connect() {
        // La tele manda un ping cada ~5 s: 30 s de silencio es conexión muerta.
        val (sock, _) = AndroidTvTls.open(host, port, identity, pinnedSha256, readTimeoutMs = 30_000)
        socket = sock
        Thread({ readLoop(sock.inputStream, sock.outputStream) }, "atv-remote-$host").apply {
            isDaemon = true
            start()
        }
    }

    fun isAlive(): Boolean = !closed && socket?.isClosed == false

    fun sendKey(key: AndroidTvKey): Boolean = send(AndroidTvRemoteProtocol.remoteKeyInject(key.code))

    private fun send(payload: ByteArray): Boolean {
        val sock = socket ?: return false
        return runCatching {
            synchronized(writeLock) { AndroidTvRemoteProtocol.writeFramed(sock.outputStream, payload) }
            true
        }.getOrElse { e ->
            shutdown(e)
            false
        }
    }

    private fun readLoop(input: InputStream, output: OutputStream) {
        var error: Throwable? = null
        try {
            while (!closed) {
                val frame = AndroidTvRemoteProtocol.readFramed(input) ?: break
                val event = AndroidTvRemoteProtocol.parseRemote(frame)
                val reply = when (event) {
                    RemoteEvent.Configure -> AndroidTvRemoteProtocol.remoteConfigure(
                        clientInfo.model, clientInfo.vendor, clientInfo.appVersion, clientInfo.packageName
                    )
                    RemoteEvent.SetActive -> AndroidTvRemoteProtocol.remoteSetActive()
                    is RemoteEvent.Ping -> AndroidTvRemoteProtocol.remotePingResponse(event.value)
                    else -> null
                }
                if (reply != null) synchronized(writeLock) { AndroidTvRemoteProtocol.writeFramed(output, reply) }
                onEvent(event)
            }
        } catch (t: Throwable) {
            error = t
        }
        shutdown(error)
    }

    private fun shutdown(error: Throwable?) {
        if (!closedFlag.compareAndSet(false, true)) return
        runCatching { socket?.close() }
        onClosed(error)
    }

    override fun close() = shutdown(null)
}
