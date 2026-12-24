package com.personal.castly.cast

import com.personal.castly.cast.AndroidTvRemoteProtocol.RemoteEvent
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AndroidTvRemoteClientTest {

    private val tv = FakeGoogleTv()
    private val clientHeld = HeldCertificate.Builder().rsa2048().commonName("Castly").build()
    private val identity = AndroidTvIdentity(
        arrayOf(HandshakeCertificates.Builder().heldCertificate(clientHeld).build().keyManager),
        clientHeld.certificate
    )
    private val info = AndroidTvClientInfo("Pixel 8", "Google", "1.0.0", "com.personal.castly")

    @After
    fun tearDown() = tv.close()

    @Test
    fun `empareja con el codigo de la tele y devuelve la huella de su certificado`() {
        AndroidTvPairing("127.0.0.1", identity, tv.pairingPort).use { pairing ->
            pairing.start("Castly (test)")
            val code = tv.shownCode
            assertNotNull("la tele debería mostrar un código", code)
            val pin = pairing.finish(code!!.lowercase())
            assertEquals(tv.fingerprint, pin)
        }
        val paired = tv.pairedClients.poll(5, TimeUnit.SECONDS)
        assertEquals(clientHeld.certificate, paired)
    }

    @Test
    fun `codigo mal tipeado se detecta sin mandarlo y se puede reintentar`() {
        AndroidTvPairing("127.0.0.1", identity, tv.pairingPort).use { pairing ->
            pairing.start("Castly (test)")
            val code = tv.shownCode!!
            val typo = "%02X".format((code.substring(0, 2).toInt(16) + 1) and 0xFF) + code.substring(2)
            try {
                pairing.finish(typo)
                fail("debería rechazar el código")
            } catch (_: AndroidTvBadCodeException) {
            }
            assertEquals(tv.fingerprint, pairing.finish(code))
        }
    }

    @Test
    fun `sesion de control responde saludo y ping y manda teclas`() {
        val events = CopyOnWriteArrayList<RemoteEvent>()
        val gotVolume = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val session = AndroidTvRemoteSession(
            host = "127.0.0.1",
            identity = identity,
            pinnedSha256 = tv.fingerprint,
            clientInfo = info,
            onEvent = { e -> events += e; if (e is RemoteEvent.Volume) gotVolume.countDown() },
            onClosed = { closed.countDown() },
            port = tv.remotePort
        )
        session.connect()

        val configure = tv.nextRemote()!!.message(1)!!
        assertEquals(AndroidTvRemoteProtocol.FEATURES, configure.int(1))
        assertEquals("Pixel 8", configure.message(2)!!.string(1))
        assertEquals(AndroidTvRemoteProtocol.FEATURES, tv.nextRemote()!!.message(2)!!.int(1))
        assertEquals(42, tv.nextRemote()!!.message(9)!!.int(1))

        assertTrue(gotVolume.await(5, TimeUnit.SECONDS))
        assertTrue(events.contains(RemoteEvent.Started(true)))
        assertTrue(events.contains(RemoteEvent.Volume(20, 100, false)))

        assertTrue(session.sendKey(AndroidTvKey.DPAD_CENTER))
        val key = tv.nextRemote()!!.message(10)!!
        assertEquals(23, key.int(1))
        assertEquals(AndroidTvRemoteProtocol.DIRECTION_SHORT, key.int(2))

        session.close()
        assertTrue(closed.await(5, TimeUnit.SECONDS))
        assertFalse(session.isAlive())
    }

    @Test
    fun `rechaza una tele con otro certificado que el emparejado`() {
        val session = AndroidTvRemoteSession(
            host = "127.0.0.1",
            identity = identity,
            pinnedSha256 = "00".repeat(32),
            clientInfo = info,
            onEvent = {},
            onClosed = {},
            port = tv.remotePort
        )
        try {
            session.connect()
            fail("no debería conectar con un certificado distinto")
        } catch (_: IOException) {
            // SSLHandshakeException por la huella distinta: esperado
        }
        assertFalse(session.isAlive())
    }

    @Test
    fun `no abre conexiones fuera de la red local`() {
        try {
            AndroidTvPairing("8.8.8.8", identity, tv.pairingPort).start("x")
            fail("no debería conectar a una IP pública")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("red local"))
        }
        assertFalse(AndroidTvTls.isReachable("8.8.8.8"))
    }
}
