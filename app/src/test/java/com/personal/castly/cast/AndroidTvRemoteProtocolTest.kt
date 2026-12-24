package com.personal.castly.cast

import com.personal.castly.cast.AndroidTvRemoteProtocol.RemoteEvent
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey

class AndroidTvRemoteProtocolTest {

    @Test
    fun `framing con prefijo varint ida y vuelta, incluso de mas de 127 bytes`() {
        val big = ByteArray(300) { it.toByte() }
        val out = ByteArrayOutputStream()
        AndroidTvRemoteProtocol.writeFramed(out, big)
        AndroidTvRemoteProtocol.writeFramed(out, byteArrayOf(1, 2, 3))
        val bytes = out.toByteArray()
        // 300 = 0xAC 0x02 en varint
        assertEquals(0xAC.toByte(), bytes[0])
        assertEquals(0x02.toByte(), bytes[1])
        val input = ByteArrayInputStream(bytes)
        assertArrayEquals(big, AndroidTvRemoteProtocol.readFramed(input))
        assertArrayEquals(byteArrayOf(1, 2, 3), AndroidTvRemoteProtocol.readFramed(input))
        assertNull(AndroidTvRemoteProtocol.readFramed(input))
    }

    @Test
    fun `pairing request lleva version, estado OK y nombres`() {
        val msg = AndroidTvRemoteProtocol.decode(AndroidTvRemoteProtocol.pairingRequest("Castly (Pixel)"))
        assertEquals(2, msg.int(1))
        assertEquals(200, msg.int(2))
        val req = msg.message(10)!!
        assertEquals("atvremote", req.string(1))
        assertEquals("Castly (Pixel)", req.string(2))
    }

    @Test
    fun `opciones y configuracion piden codigo hexadecimal de 6 con rol input`() {
        val options = AndroidTvRemoteProtocol.decode(AndroidTvRemoteProtocol.pairingOptions()).message(20)!!
        assertEquals(3, options.message(1)!!.int(1))
        assertEquals(6, options.message(1)!!.int(2))
        assertEquals(1, options.int(3))
        val config = AndroidTvRemoteProtocol.decode(AndroidTvRemoteProtocol.pairingConfiguration()).message(30)!!
        assertEquals(3, config.message(1)!!.int(1))
        assertEquals(1, config.int(2))
    }

    @Test
    fun `respuesta de emparejamiento se interpreta por estado y paso`() {
        val ack = AndroidTvRemoteProtocol.ProtoWriter().varint(1, 2).varint(2, 200)
            .message(11, AndroidTvRemoteProtocol.ProtoWriter().string(1, "TV")).toByteArray()
        assertEquals(AndroidTvRemoteProtocol.PairingReply(200, 11), AndroidTvRemoteProtocol.parsePairingReply(ack))
        val bad = AndroidTvRemoteProtocol.ProtoWriter().varint(1, 2).varint(2, 402).toByteArray()
        assertEquals(402, AndroidTvRemoteProtocol.parsePairingReply(bad).status)
    }

    @Test
    fun `normaliza el codigo tipeado`() {
        assertEquals("A1B2C3", AndroidTvRemoteProtocol.normalizeCode(" a1b-2c3 "))
        assertNull(AndroidTvRemoteProtocol.normalizeCode("A1B2C"))
        assertNull(AndroidTvRemoteProtocol.normalizeCode("A1B2CZ"))
    }

    @Test
    fun `bytes sin signo quitan el cero de BigInteger`() {
        assertArrayEquals(byteArrayOf(1, 0, 1), AndroidTvRemoteProtocol.unsignedBytes(BigInteger.valueOf(65537)))
        assertArrayEquals(byteArrayOf(0xFF.toByte()), AndroidTvRemoteProtocol.unsignedBytes(BigInteger.valueOf(255)))
    }

    @Test
    fun `secreto coincide con el calculo de referencia y valida el byte de control`() {
        val client = HeldCertificate.Builder().rsa2048().commonName("cliente").build().certificate.publicKey as RSAPublicKey
        val server = HeldCertificate.Builder().rsa2048().commonName("tv").build().certificate.publicKey as RSAPublicKey
        val code = FakeGoogleTv.codeFor(client, server, byteArrayOf(0x3C, 0x7E))

        val secret = AndroidTvRemoteProtocol.computeSecret(client, server, code)
        assertNotNull(secret)
        // Referencia independiente, en hex como lo hace androidtvremote2
        val ref = MessageDigest.getInstance("SHA-256").apply {
            update(hex(client.modulus.toString(16)))
            update(hex(client.publicExponent.toString(16)))
            update(hex(server.modulus.toString(16)))
            update(hex(server.publicExponent.toString(16)))
            update(hex(code.substring(2)))
        }.digest()
        assertArrayEquals(ref, secret)

        // Primer byte cambiado: el control falla y no se manda nada al TV
        val wrongFirst = "%02X".format((code.substring(0, 2).toInt(16) + 1) and 0xFF) + code.substring(2)
        assertNull(AndroidTvRemoteProtocol.computeSecret(client, server, wrongFirst))
    }

    @Test
    fun `mensajes de control y eventos del TV`() {
        val key = AndroidTvRemoteProtocol.decode(AndroidTvRemoteProtocol.remoteKeyInject(AndroidTvKey.DPAD_UP.code)).message(10)!!
        assertEquals(19, key.int(1))
        assertEquals(3, key.int(2))

        val conf = AndroidTvRemoteProtocol.decode(
            AndroidTvRemoteProtocol.remoteConfigure("Pixel 8", "Google", "1.0.0", "com.personal.castly")
        ).message(1)!!
        assertEquals(AndroidTvRemoteProtocol.FEATURES, conf.int(1))
        assertEquals("Pixel 8", conf.message(2)!!.string(1))
        assertEquals("com.personal.castly", conf.message(2)!!.string(5))

        val w = AndroidTvRemoteProtocol.ProtoWriter()
        assertEquals(RemoteEvent.Ping(9), AndroidTvRemoteProtocol.parseRemote(w.message(8, AndroidTvRemoteProtocol.ProtoWriter().varint(1, 9)).toByteArray()))
        val vol = AndroidTvRemoteProtocol.ProtoWriter().message(
            50, AndroidTvRemoteProtocol.ProtoWriter().varint(6, 100).varint(7, 35).varint(8, 1)
        ).toByteArray()
        assertEquals(RemoteEvent.Volume(35, 100, true), AndroidTvRemoteProtocol.parseRemote(vol))
        val start = AndroidTvRemoteProtocol.ProtoWriter().message(40, AndroidTvRemoteProtocol.ProtoWriter().varint(1, 1)).toByteArray()
        assertEquals(RemoteEvent.Started(true), AndroidTvRemoteProtocol.parseRemote(start))
        assertTrue(AndroidTvRemoteProtocol.parseRemote(AndroidTvRemoteProtocol.remoteSetActive()) is RemoteEvent.SetActive)
    }

    private fun hex(s: String): ByteArray {
        val even = if (s.length % 2 == 1) "0$s" else s
        return even.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}
