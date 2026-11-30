package com.personal.castly.core.stream

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AllowedClientTest {

    @After
    fun reset() {
        MediaStreamServer.allowedClient = null
    }

    @Test
    fun `sin TV elegido solo puede el propio celular`() {
        MediaStreamServer.allowedClient = null
        assertFalse(MediaStreamServer.isAllowed("192.168.0.77"))
        assertTrue(MediaStreamServer.isAllowed("127.0.0.1"))
        assertTrue(MediaStreamServer.isAllowed("10.1.0.5", isOwnAddress = true))
    }

    @Test
    fun `con TV elegido solo pasan el TV y el propio celular`() {
        MediaStreamServer.allowedClient = "192.168.0.20"
        assertTrue(MediaStreamServer.isAllowed("192.168.0.20"))
        assertTrue(MediaStreamServer.isAllowed("::ffff:192.168.0.20"))
        assertTrue(MediaStreamServer.isAllowed("127.0.0.1"))
        assertFalse(MediaStreamServer.isAllowed("192.168.0.77"))
        assertFalse(MediaStreamServer.isAllowed(null))
    }

    @Test
    fun `el propio equipo siempre puede, aunque use su IP de la red`() {
        MediaStreamServer.allowedClient = "192.168.0.20"
        assertTrue(MediaStreamServer.isAllowed("10.1.0.5", isOwnAddress = true))
    }

    @Test
    fun `allowedClient normaliza prefijo ipv4 mapeado y barra inicial`() {
        MediaStreamServer.allowedClient = "::ffff:192.168.0.20"
        assertTrue(MediaStreamServer.isAllowed("192.168.0.20"))
        assertTrue(MediaStreamServer.isAllowed("/192.168.0.20"))
    }
}
