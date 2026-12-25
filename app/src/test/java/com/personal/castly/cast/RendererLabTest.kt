package com.personal.castly.cast

import com.personal.castly.core.stream.MediaStreamServer
import com.personal.castly.core.stream.UpstreamClient
import com.personal.castly.core.stream.lab.FixtureServer
import com.personal.castly.core.stream.lab.HlsFixtures
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.URL

/**
 * La cadena completa de la app (HLS del "CDN" -> servidor del stream -> SetAVTransportURI/Play)
 * contra un renderer de verdad: Kodi, la TV virtual con VLC o un TV. Se saltea si no se indica.
 *
 *     python tools/find_renderers.py          (o tools/kodi_renderer.py)
 *     $env:CASTLY_RENDERER = "<url de descripción>"
 *     ./gradlew :app:testDebugUnitTest --tests "*RendererLabTest*"
 *
 * Deja el resultado en app/build/renderer-lab/report.md.
 */
class RendererLabTest {

    private val location: String? = System.getenv("CASTLY_RENDERER")
    private lateinit var device: DiscoveredDevice

    @Before
    fun setUp() {
        assumeTrue("CASTLY_RENDERER no está definido", location != null)
        assumeTrue("ffmpeg no está instalado", HlsFixtures.ffmpeg != null)
        HlsFixtures.ensure()
        val found = SsdpDiscovery.describe(location!!, null)
        assertNotNull("$location no es un renderer (no tiene AVTransport)", found)
        device = found!!
    }

    /**
     * Castea un VOD de 30 s armado con los segmentos del vivo de prueba. [slowSegment] devuelve
     * cuántos ms tarda el "CDN" en contestar cada segmento (para simular trabas).
     */
    private fun <T> withCast(case: String, slowSegment: (index: Int) -> Long = { 0 }, block: suspend (startMs: Long) -> T): T = runBlocking {
        note(case, "Renderer: ${device.friendlyName} (${device.manufacturer} ${device.modelName}) en $location")
        FixtureServer(HlsFixtures.dir).use { cdn ->
            val segments = HlsFixtures.segmentsOf("live")
            cdn.override = { path ->
                val index = segments.indexOf(path.removePrefix("live/"))
                when {
                    path == "lab/index.m3u8" -> FixtureServer.Response(200, buildString {
                        appendLine("#EXTM3U"); appendLine("#EXT-X-TARGETDURATION:2"); appendLine("#EXT-X-MEDIA-SEQUENCE:0")
                        segments.forEach { appendLine("#EXTINF:2.0,"); appendLine("../live/$it") }
                        appendLine("#EXT-X-ENDLIST")
                    }.toByteArray(), "application/vnd.apple.mpegurl")
                    index >= 0 && slowSegment(index) > 0 -> { Thread.sleep(slowSegment(index)); null }
                    else -> null
                }
            }
            MediaStreamServer.start(UpstreamClient())
            try {
                val session = MediaStreamServer.prepareHls(cdn.baseUrl + "lab/index.m3u8", emptyMap())
                // La IP con la que el renderer ve a esta PC (puede haber adaptadores virtuales)
                val streamUrl = MediaStreamServer.urlFor(session).let { url ->
                    url.replace(URL(url).host, localAddressTowards(URL(device.avTransportControlUrl).host))
                }
                note(case, "Stream: $streamUrl")
                val mimeTypes = DlnaController.mimeTypesFor(device, DlnaController.TS_MIME_TYPES)
                val offered = mutableListOf<String>()
                val start = System.currentTimeMillis()
                val result = DlnaController.cast(device, streamUrl, "Castly lab", mimeTypes, seekable = false) { mime ->
                    offered += mime
                    MediaStreamServer.setContentType(session, mime)
                }
                note(case, "Cast: $result (tipos ofrecidos: $offered) en ${System.currentTimeMillis() - start} ms")
                assertEquals(DlnaController.CastResult.Ok, result)
                try {
                    block(start)
                } finally {
                    DlnaController.stop(device)
                }
            } finally {
                MediaStreamServer.stop()
            }
        }
    }

    @Test
    fun castsTheConvertedHlsAndPlays() = withCast("normal") { start ->
        note("normal", "Formatos que declara (Sink): ${DlnaController.getProtocolInfo(device)?.let { DlnaController.parseSink(it).size } ?: "no contesta GetProtocolInfo"}")
        var state: String? = null
        while (System.currentTimeMillis() - start < 30_000) {
            state = DlnaController.getTransportInfo(device)?.state
            if (state == "PLAYING") break
            delay(500)
        }
        note("normal", "Estado: $state a los ${System.currentTimeMillis() - start} ms")
        assertEquals("el renderer no llegó a reproducir", "PLAYING", state)

        val first = DlnaController.getPositionInfo(device)
        delay(4_000)
        val second = DlnaController.getPositionInfo(device)
        note("normal", "Posición: ${first?.positionMs} ms -> ${second?.positionMs} ms (TrackURI: ${second?.trackUri})")
        assertTrue("la posición no avanza", (second?.positionMs ?: 0) > (first?.positionMs ?: 0))
    }

    /**
     * Lo que pasó con sololatino: el CDN deja de contestar más de 30 s a mitad del video. El TV se
     * queda sin datos; antes Kodi cortaba a los ~20 s y al reconectarse recibía el stream desde
     * el principio, así que abandonaba.
     */
    @Test
    fun survivesACdnThatStallsHalfAMinute() = withCast("cdn-trabado", slowSegment = { if (it == 5) 35_000 else 0 }) { start ->
        // La posición que informa Kodi sigue corriendo aunque esté sin datos: lo que importa es si
        // abandona. El CDN vuelve a los ~31 s; antes de eso el TV no tiene que cortar. (Kodi trata el
        // stream como un vivo: su reloj sigue durante la traba y después descarta lo "atrasado",
        // así que termina antes de mostrar todo; un TV que pausa al quedarse sin datos lo muestra entero.)
        var stoppedAt: Long? = null
        var last: String? = null
        while (System.currentTimeMillis() - start < 90_000) {
            val elapsed = System.currentTimeMillis() - start
            val state = DlnaController.getTransportInfo(device)?.state ?: "SIN RESPUESTA"
            if (state != last) note("cdn-trabado", "a los ${elapsed / 1000} s: $state")
            last = state
            if (state == "STOPPED" || state == "NO_MEDIA_PRESENT") {
                stoppedAt = elapsed
                break
            }
            delay(1_000)
        }
        note("cdn-trabado", "Terminó a los ${stoppedAt?.div(1000) ?: "—"} s (el CDN se traba en el segundo 10 del video y ~31 s)")
        assertNotEquals("el TV dejó de contestar", "SIN RESPUESTA", last)
        assertTrue("el TV abandonó durante la traba (a los ${stoppedAt?.div(1000)} s)", stoppedAt == null || stoppedAt >= 33_000)
    }

    /**
     * Un vivo (como un partido) cuyo CDN deja de entregar segmentos 30 s. El playlist sigue
     * actualizándose; el TV tiene que seguir mostrando el partido cuando el CDN vuelve.
     */
    @Test
    fun liveSurvivesACdnStall() = runBlocking {
        val case = "vivo-cdn-trabado"
        note(case, "Renderer: ${device.friendlyName} en $location")
        FixtureServer(HlsFixtures.dir).use { cdn ->
            val segments = HlsFixtures.segmentsOf("live")
            val t0 = System.currentTimeMillis()
            val stallFrom = 20_000L
            val stallUntil = 50_000L
            cdn.override = { path ->
                val elapsed = System.currentTimeMillis() - t0
                when {
                    // Un segmento nuevo cada 2 s (tiempo real), ventana de 4, contenido en loop
                    path == "vivo/index.m3u8" -> {
                        val head = 4 + (elapsed / 2000).toInt()
                        FixtureServer.Response(200, buildString {
                            appendLine("#EXTM3U"); appendLine("#EXT-X-TARGETDURATION:2"); appendLine("#EXT-X-MEDIA-SEQUENCE:${head - 4}")
                            for (i in head - 4 until head) { appendLine("#EXTINF:2.0,"); appendLine("../live/${segments[i % segments.size]}") }
                        }.toByteArray(), "application/vnd.apple.mpegurl")
                    }
                    path.startsWith("live/") && elapsed in stallFrom until stallUntil -> { Thread.sleep(stallUntil - elapsed); null }
                    else -> null
                }
            }
            MediaStreamServer.start(UpstreamClient())
            try {
                val session = MediaStreamServer.prepareHls(cdn.baseUrl + "vivo/index.m3u8", emptyMap())
                val streamUrl = MediaStreamServer.urlFor(session).let { url ->
                    url.replace(URL(url).host, localAddressTowards(URL(device.avTransportControlUrl).host))
                }
                val result = DlnaController.cast(device, streamUrl, "Castly vivo", DlnaController.TS_MIME_TYPES, seekable = false) {
                    MediaStreamServer.setContentType(session, it)
                }
                note(case, "Cast: $result; el CDN se traba de ${stallFrom / 1000} a ${stallUntil / 1000} s")
                assertEquals(DlnaController.CastResult.Ok, result)
                var last: String? = null
                var stoppedAt: Long? = null
                while (System.currentTimeMillis() - t0 < 90_000) {
                    val elapsed = System.currentTimeMillis() - t0
                    val state = DlnaController.getTransportInfo(device)?.state ?: "SIN RESPUESTA"
                    if (state != last) note(case, "a los ${elapsed / 1000} s: $state")
                    last = state
                    if (state == "STOPPED" || state == "NO_MEDIA_PRESENT") {
                        stoppedAt = elapsed
                        break
                    }
                    delay(1_000)
                }
                note(case, if (stoppedAt == null) "Siguió reproduciendo hasta el final de la prueba (90 s)" else "Se cortó a los ${stoppedAt / 1000} s")
                DlnaController.stop(device)
                assertNotEquals("el TV dejó de contestar", "SIN RESPUESTA", last)
                assertEquals("el TV abandonó el vivo a los ${stoppedAt?.div(1000)} s", null, stoppedAt)
            } finally {
                MediaStreamServer.stop()
            }
        }
    }

    /**
     * Un stream real (el que muestra el modo diagnóstico) por la misma cadena que la app:
     *
     *     $env:CASTLY_SOURCE = "<url del .m3u8>"; $env:CASTLY_REFERER = "<página del reproductor>"
     */
    @Test
    fun castsARealStream() = runBlocking<Unit> {
        val source = System.getenv("CASTLY_SOURCE")
        assumeTrue("CASTLY_SOURCE no está definido", source != null)
        val case = "stream-real"
        val headers = buildMap {
            put("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36")
            System.getenv("CASTLY_REFERER")?.let { referer ->
                put("Referer", referer)
                put("Origin", URL(referer).let { "${it.protocol}://${it.host}" })
            }
        }
        note(case, "Renderer: ${device.friendlyName} en $location")
        note(case, "Fuente: $source")
        MediaStreamServer.start(UpstreamClient())
        try {
            val session = MediaStreamServer.prepareHls(source!!, headers)
            val streamUrl = MediaStreamServer.urlFor(session).let { url ->
                url.replace(URL(url).host, localAddressTowards(URL(device.avTransportControlUrl).host))
            }.let { url ->
                // Un proxy que registra los pedidos del TV (p.ej. CASTLY_STREAM_PORT=46001)
                System.getenv("CASTLY_STREAM_PORT")?.let { url.replace(":${URL(url).port}/", ":$it/") } ?: url
            }
            val start = System.currentTimeMillis()
            val result = DlnaController.cast(device, streamUrl, "Castly stream real", DlnaController.TS_MIME_TYPES, seekable = false) {
                MediaStreamServer.setContentType(session, it)
            }
            note(case, "Cast: $result en ${System.currentTimeMillis() - start} ms")
            assertEquals(DlnaController.CastResult.Ok, result)
            var last: String? = null
            while (System.currentTimeMillis() - start < 45_000) {
                val info = DlnaController.getTransportInfo(device)
                val state = info?.let { "${it.state} (${it.status})" } ?: "SIN RESPUESTA"
                if (state != last) {
                    val position = DlnaController.getPositionInfo(device)?.positionMs
                    note(case, "a los ${(System.currentTimeMillis() - start) / 1000} s: $state, posición ${position} ms")
                }
                last = state
                delay(1_000)
            }
            note(case, "Posición final: ${DlnaController.getPositionInfo(device)?.positionMs} ms")
            DlnaController.stop(device)
        } finally {
            MediaStreamServer.stop()
        }
    }

    private fun localAddressTowards(host: String): String = DatagramSocket().use { socket ->
        socket.connect(InetSocketAddress(host, 1900))
        socket.localAddress.hostAddress ?: host
    }

    companion object {
        private val report = java.util.concurrent.ConcurrentSkipListMap<String, MutableList<String>>()

        fun note(case: String, line: String) {
            report.getOrPut(case) { mutableListOf() } += line
            println("[renderer-lab:$case] $line")
        }

        @AfterClass @JvmStatic
        fun writeReport() {
            if (report.isEmpty()) return
            File("build/renderer-lab").apply { mkdirs() }.resolve("report.md").writeText(
                "# Prueba contra renderer\n" + report.entries.joinToString("") { (case, lines) ->
                    "\n## $case\n\n" + lines.joinToString("\n") { "- $it" } + "\n"
                }
            )
        }
    }
}
