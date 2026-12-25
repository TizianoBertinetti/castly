package com.personal.castly.core.stream

import com.personal.castly.core.sniffer.VideoSnifferClient
import com.personal.castly.core.stream.lab.FixtureServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.file.Files

class UpstreamClientTest {

    private val root: File = Files.createTempDirectory("upstream").toFile()
    private val local = FixtureServer(root)

    @After
    fun tearDown() {
        local.close()
        root.deleteRecursively()
    }

    /** Se revisa la dirección a la que se conectó en cada salto, así que cubre redirecciones y DNS por igual. */
    @Test
    fun `con publicOnly no le pide nada a la red local`() {
        local.override = { FixtureServer.Response(200, "privado".toByteArray()) }
        val error = assertThrows(IOException::class.java) {
            UpstreamClient(publicOnly = true).fetchText("${local.baseUrl}admin", emptyMap())
        }
        assertEquals(UpstreamClient.LOCAL_NETWORK_REFUSED, error.message)
        assertTrue("El pedido no tiene que llegar al equipo local", local.requests.isEmpty())
        // Una lista IPTV que carga el usuario sí puede estar en su red
        assertEquals("privado", UpstreamClient().fetchText("${local.baseUrl}lista.m3u", emptyMap()).body)
    }

    @Test
    fun `un nombre que resuelve a la red local se rechaza`() {
        assertThrows(UnknownHostException::class.java) { UpstreamClient.PUBLIC_DNS.lookup("localhost") }
    }

    @Test
    fun `direcciones publicas y locales`() {
        fun ok(ip: String) = VideoSnifferClient.isPublicAddress(InetAddress.getByName(ip))
        listOf("8.8.8.8", "2606:4700:4700::1111", "64:ff9b::808:808").forEach { assertTrue(it, ok(it)) }
        listOf("127.0.0.1", "192.168.1.1", "10.0.0.1", "169.254.1.1", "0.0.0.0", "::1", "::", "fe80::1", "fd00::1",
            "64:ff9b::c0a8:101").forEach { assertFalse(it, ok(it)) }
    }

    /** Los mensajes de error van al log del sistema, que sobrevive a R8. */
    @Test
    fun `los errores no muestran los tokens de la URL`() {
        local.override = { FixtureServer.Response(403, ByteArray(0)) }
        val error = assertThrows(IOException::class.java) {
            UpstreamClient().fetchText("${local.baseUrl}v/index.m3u8?token=secreto", emptyMap())
        }
        assertEquals("HTTP 403 en ${UpstreamClient.hostOf(local.baseUrl)}", error.message)
        assertEquals("cdn.example", UpstreamClient.hostOf("https://u:clave@cdn.example/a?token=1"))
    }

    @Test
    fun `no repite las cookies y vale la mas nueva`() {
        local.override = { FixtureServer.Response(200, "ok".toByteArray()) }
        UpstreamClient(cookieProvider = { "sesion=nueva; b=2" }).fetchText("${local.baseUrl}v", mapOf("Cookie" to "sesion=vieja; a=1"))
        assertEquals("sesion=nueva; a=1; b=2", local.lastCookie)
    }
}
