package com.personal.castly.cast

import com.personal.castly.core.stream.MediaStreamServer
import com.personal.castly.core.stream.UpstreamClient
import com.personal.castly.core.stream.lab.FixtureServer
import com.personal.castly.core.stream.lab.HlsFixtures
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.Socket

/**
 * Laboratorio contra el **emulador de Google TV** de Android Studio (imagen `google-tv`, trae el receptor
 * Cast `mediashell`). Opt-in: `-Dcastly.gtv=127.0.0.1:18009` con `adb forward tcp:18009 tcp:8009`.
 * El emulador llega a la PC por `10.0.2.2`, así que el stream se le ofrece con ese host.
 */
class GoogleTvEmulatorLabTest {

    private val target: Pair<String, Int>? = System.getProperty("castly.gtv")
        ?.takeIf { it.isNotBlank() && it != "false" }
        ?.let { it.substringBefore(':') to it.substringAfter(':').toInt() }

    private fun device(): DiscoveredDevice {
        val (host, port) = target!!
        return DiscoveredDevice(
            id = "${CastV2Protocol.CAST_DEVICE_ID_PREFIX}emulador-gtv",
            friendlyName = "Google TV (emulador)",
            manufacturer = "Google Cast",
            modelName = "Smart TV",
            address = host,
            locationUrl = CastV2Protocol.buildLocationUrl(host, port, "emulador-gtv", "Google TV (emulador)", "Smart TV"),
            avTransportControlUrl = "",
            renderingControlUrl = "",
            connectionManagerControlUrl = ""
        )
    }

    @Test
    fun `abre el reproductor de Google Cast`() {
        assumeTrue("sin -Dcastly.gtv", target != null)
        val (host, port) = target!!
        ChromecastClient(host, port).use { c ->
            c.connect()
            val started = System.currentTimeMillis()
            val transport = runCatching { c.ensureMediaApp() }
            println("LAUNCH: ${transport.getOrNull() ?: transport.exceptionOrNull()?.message} en ${System.currentTimeMillis() - started} ms")
            println("TV: ${c.inboundSummary()}")
            assertTrue(transport.exceptionOrNull()?.message ?: "", transport.isSuccess)
        }
    }

    @Test
    fun `reproduce un HLS convertido por el servidor del celular`() {
        assumeTrue("sin -Dcastly.gtv", target != null)
        assumeTrue("ffmpeg no está instalado", HlsFixtures.ffmpeg != null)
        HlsFixtures.ensure()
        val cdn = FixtureServer(HlsFixtures.dir)
        val trace = mutableListOf<String>()
        try {
            MediaStreamServer.start(UpstreamClient())
            val session = MediaStreamServer.prepareHls(cdn.baseUrl + "ts/index.m3u8", emptyMap())
            val local = MediaStreamServer.urlFor(session)
            val forTv = local.replace(Regex("^http://[^/:]+"), "http://10.0.2.2")
            println("Stream para el TV: $forTv")
            val dev = device()
            val result = runBlocking {
                ChromecastController.cast(
                    device = dev,
                    streamUrl = forTv,
                    title = "Prueba Castly",
                    mimeTypes = listOf("video/mp2t"),
                    seekable = true,
                    subtitlesUrl = null,
                    trace = { trace += it; println("· $it") },
                    onMimeSelected = {}
                )
            }
            println("Resultado: $result")
            assertEquals(DlnaController.CastResult.Ok, result)

            var state = "?"
            val deadline = System.currentTimeMillis() + 40_000
            while (System.currentTimeMillis() < deadline) {
                state = runBlocking { ChromecastController.getTransportInfo(dev) }?.state ?: "sin estado"
                val pos = ChromecastController.getPositionInfo(dev)?.positionMs
                println("Estado del TV: $state · posición ${pos ?: "?"} ms · pedidos al CDN ${cdn.requests.size}")
                if (state == "PLAYING" && (pos ?: 0) > 1_500) break
                Thread.sleep(2_000)
            }
            assertEquals("PLAYING", state)
        } finally {
            runBlocking { runCatching { ChromecastController.stop(device()) } }
            MediaStreamServer.stop()
            cdn.close()
        }
    }

    @Test
    fun `el emulador no tiene control remoto Android TV`() {
        assumeTrue("sin -Dcastly.gtv", target != null)
        // Dato del laboratorio (dic 2026): la imagen google-tv API 36 no levanta el 6466/6467.
        val open = runCatching { Socket(target!!.first, 16466).close(); true }.getOrDefault(false)
        println("Puerto de control remoto reenviado abierto: $open")
    }
}
