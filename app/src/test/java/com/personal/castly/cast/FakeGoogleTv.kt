package com.personal.castly.cast

import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.io.Closeable
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * Google TV falso en `127.0.0.1`: un puerto de emparejamiento y uno de control, ambos TLS con
 * certificado de cliente obligatorio, como el de verdad. Guarda lo que recibe para que el test lo mire.
 */
class FakeGoogleTv : Closeable {
    val held: HeldCertificate = HeldCertificate.Builder().rsa2048().commonName("Fake Google TV").build()
    val fingerprint: String = AndroidTvRemoteProtocol.fingerprint(held.certificate.encoded)

    /** Código que "muestra en pantalla" una vez configurado el emparejamiento. */
    @Volatile var shownCode: String? = null
    @Volatile var clientCertSeen: X509Certificate? = null
    val pairedClients = LinkedBlockingQueue<X509Certificate>()
    val remoteReceived = LinkedBlockingQueue<AndroidTvRemoteProtocol.Proto>()

    private val ctx: SSLContext = SSLContext.getInstance("TLS").apply {
        val hc = HandshakeCertificates.Builder().heldCertificate(held).build()
        init(arrayOf(hc.keyManager), arrayOf(AcceptAnyClient()), SecureRandom())
    }
    private val pairingServer = serverSocket()
    private val remoteServer = serverSocket()
    val pairingPort: Int get() = pairingServer.localPort
    val remotePort: Int get() = remoteServer.localPort

    init {
        thread("fake-atv-pairing") { runCatching { pairingServer.accept() }.getOrNull()?.let(::servePairing) }
        thread("fake-atv-remote") { runCatching { remoteServer.accept() }.getOrNull()?.let(::serveRemote) }
    }

    private fun serverSocket(): SSLServerSocket =
        (ctx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).apply {
            needClientAuth = true
        }

    private fun reply(status: Int, field: Int?): ByteArray = AndroidTvRemoteProtocol.ProtoWriter()
        .varint(1, 2).varint(2, status.toLong())
        .apply { if (field != null) message(field, AndroidTvRemoteProtocol.ProtoWriter()) }
        .toByteArray()

    private fun servePairing(sock: java.net.Socket) = (sock as SSLSocket).use { s ->
        s.startHandshake()
        val client = s.session.peerCertificates.first() as X509Certificate
        clientCertSeen = client
        val input = s.inputStream
        val out = s.outputStream
        while (true) {
            val msg = AndroidTvRemoteProtocol.decode(AndroidTvRemoteProtocol.readFramed(input) ?: return)
            when {
                msg.has(10) -> AndroidTvRemoteProtocol.writeFramed(out, reply(200, 11))
                msg.has(20) -> AndroidTvRemoteProtocol.writeFramed(out, reply(200, 20))
                msg.has(30) -> {
                    val suffix = ByteArray(2).also { SecureRandom().nextBytes(it) }
                    shownCode = codeFor(client.publicKey as RSAPublicKey, held.certificate.publicKey as RSAPublicKey, suffix)
                    AndroidTvRemoteProtocol.writeFramed(out, reply(200, 31))
                }
                msg.has(40) -> {
                    val expected = AndroidTvRemoteProtocol.computeSecret(
                        client.publicKey as RSAPublicKey, held.certificate.publicKey as RSAPublicKey, shownCode!!
                    )
                    val ok = expected != null && expected.contentEquals(msg.message(40)!!.bytes(1))
                    AndroidTvRemoteProtocol.writeFramed(out, if (ok) reply(200, 41) else reply(402, null))
                    if (ok) pairedClients.put(client)
                    return
                }
            }
        }
    }

    private fun serveRemote(sock: java.net.Socket) = (sock as SSLSocket).use { s ->
        s.startHandshake()
        val input = s.inputStream
        val out = s.outputStream
        fun send(w: AndroidTvRemoteProtocol.ProtoWriter) = AndroidTvRemoteProtocol.writeFramed(out, w.toByteArray())
        fun receive(): AndroidTvRemoteProtocol.Proto? =
            AndroidTvRemoteProtocol.readFramed(input)?.let(AndroidTvRemoteProtocol::decode)?.also { remoteReceived.put(it) }
        val w = { AndroidTvRemoteProtocol.ProtoWriter() }

        send(w().message(1, w().varint(1, 622).message(2, w().string(1, "Fake TV").string(2, "Google"))))
        receive() ?: return
        send(w().message(2, w().varint(1, 622)))
        receive() ?: return
        send(w().message(8, w().varint(1, 42).varint(2, 0)))
        receive() ?: return
        send(w().message(40, w().varint(1, 1)))
        send(w().message(50, w().varint(6, 100).varint(7, 20).varint(8, 0)))
        while (receive() != null) Unit
    }

    fun nextRemote(): AndroidTvRemoteProtocol.Proto? = remoteReceived.poll(5, TimeUnit.SECONDS)

    override fun close() {
        runCatching { pairingServer.close() }
        runCatching { remoteServer.close() }
    }

    private fun thread(name: String, block: () -> Unit) = Thread({ runCatching(block) }, name).apply {
        isDaemon = true
        start()
    }

    private class AcceptAnyClient : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    companion object {
        /** Arma un código válido como lo hace la tele: byte de control + 2 bytes al azar, en hex. */
        fun codeFor(client: RSAPublicKey, server: RSAPublicKey, suffix: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").apply {
                update(AndroidTvRemoteProtocol.unsignedBytes(client.modulus))
                update(AndroidTvRemoteProtocol.unsignedBytes(client.publicExponent))
                update(AndroidTvRemoteProtocol.unsignedBytes(server.modulus))
                update(AndroidTvRemoteProtocol.unsignedBytes(server.publicExponent))
                update(suffix)
            }.digest()
            return (byteArrayOf(digest[0]) + suffix).joinToString("") { "%02X".format(it) }
        }
    }
}
