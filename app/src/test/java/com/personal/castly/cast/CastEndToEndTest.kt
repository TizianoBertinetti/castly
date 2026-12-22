package com.personal.castly.cast

import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.MediaStreamServer
import com.personal.castly.core.stream.UpstreamClient
import com.personal.castly.core.stream.lab.FixtureServer
import com.personal.castly.core.stream.lab.HlsFixtures
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * El informe de punta a punta: un TV falso que pide el video de verdad al servidor del celular,
 * el mismo seguimiento del TV que hace CastManager y el diagnóstico final. Los tests de CastReport
 * arman las estadísticas a mano; acá se ve si lo que mide el servidor llega bien al diagnóstico
 * (así se escapó el informe que decía 0 B).
 */
class CastEndToEndTest {

    private lateinit var cdn: FixtureServer
    private lateinit var tv: FakeRenderer

    @Before
    fun setUp() {
        assumeTrue("ffmpeg no está instalado", HlsFixtures.ffmpeg != null)
        HlsFixtures.ensure()
        cdn = FixtureServer(HlsFixtures.dir)
        tv = FakeRenderer()
        MediaStreamServer.start(UpstreamClient())
    }

    @After
    fun tearDown() {
        if (::tv.isInitialized) tv.close()
        if (::cdn.isInitialized) cdn.close()
        MediaStreamServer.stop()
    }

    /** Lo que hace CastManager: preparar, mandar al TV y consultarlo hasta que el vigilante da un veredicto. */
    private fun cast(playlist: String): CastReport {
        val video = VideoUrl(url = cdn.baseUrl + playlist, type = StreamType.HLS, title = "Prueba")
        val report = CastReport(tv.device, video)
        val session = MediaStreamServer.prepareHls(video.url, emptyMap(), report.stats)
        // El TV falso está en la misma PC: la IP de la red local podría no ser alcanzable
        val url = MediaStreamServer.urlFor(session).replace(Regex("//[^:/]+:"), "//127.0.0.1:")
        val mimeTypes = runBlocking { DlnaController.mimeTypesFor(tv.device, DlnaController.TS_MIME_TYPES) }
        report.streamReady(session, url)
        report.protocolInfo = DlnaController.knownProtocolInfo(tv.device)

        val watcher = PlaybackWatcher(stoppedAfterMs = 1_000, openTimeoutMs = 10_000, loadingTimeoutMs = 30_000)
        watcher.restart(System.currentTimeMillis())
        val result = runBlocking {
            DlnaController.cast(tv.device, url, "Prueba", mimeTypes, seekable = false, trace = report::step) {
                MediaStreamServer.setContentType(session, it)
            }
        }
        if (result is DlnaController.CastResult.Failed) {
            report.castFailed(result.message)
            report.finish(result.message)
            return report
        }
        val deadline = System.currentTimeMillis() + 90_000
        while (System.currentTimeMillis() < deadline) {
            val info = runBlocking { DlnaController.getTransportInfo(tv.device) }
            report.tvState(info?.state, info?.status, null)
            watcher.check(System.currentTimeMillis(), PlaybackWatcher.Sample(info?.state, info?.status), null)?.let {
                MediaStreamServer.cancelActiveStreams()
                report.finish(it)
                return report
            }
            Thread.sleep(250)
        }
        error("el vigilante nunca terminó el cast:\n${report.toText()}")
    }

    /** El TV pide el video y lo lee hasta [limit] bytes o el final, a [bytesPerSecond] (0 = lo más rápido posible). */
    private fun watch(uri: String, limit: Long = Long.MAX_VALUE, bytesPerSecond: Int = 0, onBytes: (Long) -> Unit = {}): Long {
        val connection = URL(uri).openConnection() as HttpURLConnection
        connection.setRequestProperty("User-Agent", "TVFalso/1.0")
        connection.readTimeout = 30_000
        var got = 0L
        try {
            connection.inputStream.use { input: InputStream ->
                val buffer = ByteArray(if (bytesPerSecond > 0) bytesPerSecond / 10 else 64 * 1024)
                while (got < limit) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    got += n
                    onBytes(got)
                    if (bytesPerSecond > 0) Thread.sleep(100)
                }
            }
        } catch (_: Exception) {
            // Como un TV: si se corta, se corta
        } finally {
            connection.disconnect()
        }
        return got
    }

    private fun tvError() {
        Thread.sleep(500)
        tv.state = "STOPPED"
        tv.status = "ERROR_OCCURRED"
    }

    private fun CastReport.assertDiagnosis(title: String) {
        assertEquals(toText(), title, diagnose().title)
    }

    @Test
    fun tvThatNeverAsksForTheVideo() {
        tv.onPlay = { tvError() }
        val report = cast("ts/index.m3u8")
        assertEquals(PlaybackWatcher.COULD_NOT_PLAY, report.result)
        report.assertDiagnosis("El TV no le pidió el video al celular")
    }

    @Test
    fun tvThatReadsTheVideoAndCannotOpenIt() {
        tv.onPlay = { uri -> watch(uri, limit = 600_000); tvError() }
        val report = cast("ts/index.m3u8")
        assertTrue(report.failed)
        report.assertDiagnosis("El TV no pudo abrir el video")
        assertTrue(report.toText(), report.stats.connections.sumOf { it.bytes } >= 500_000)
    }

    /** Un TV que no entiende el formato puede dejar de leer sin cortar: no es el Wi-Fi. */
    @Test
    fun tvThatStopsReadingWithoutHangingUp() {
        cdn.override = HlsFixtures.longVod(cdn, total = 150)
        tv.onPlay = { uri ->
            val connection = URL(uri).openConnection() as HttpURLConnection
            val input = connection.inputStream
            val buffer = ByteArray(64 * 1024)
            var got = 0
            while (got < 1_000_000) got += input.read(buffer).coerceAtLeast(0)
            Thread.sleep(10_000) // trabado, con la conexión abierta
            tvError()
            Thread.sleep(3_000)
            connection.disconnect()
        }
        val report = cast("largo.m3u8")
        report.assertDiagnosis("El TV no pudo abrir el video")
    }

    @Test
    fun pageThatRefusesTheSegments() {
        cdn.override = { p -> if (p.startsWith("ts/") && p.endsWith(".ts")) FixtureServer.Response(403, "no".toByteArray(), "text/plain") else null }
        tv.onPlay = { uri -> watch(uri); tvError() }
        val report = cast("ts/index.m3u8")
        report.assertDiagnosis("La página no entregó el video")
        assertTrue(report.diagnose().advice, "HTTP 403" in report.diagnose().advice)
    }

    @Test
    fun slowPage() {
        // Con margen: la descarga arranca antes de que el TV pida, y esa ventaja no cuenta como espera
        cdn.override = { p -> if (p.startsWith("ts/") && p.endsWith(".ts")) Thread.sleep(8_000); null }
        tv.onPlay = { uri -> watch(uri, limit = 300_000); tvError() }
        val report = cast("ts/index.m3u8")
        report.assertDiagnosis("La página mandaba el video muy lento")
    }

    /** El TV de 2.4 GHz con una antena: el video sale del celular pero le llega a 300 KB/s. */
    @Test
    fun slowWifiToTheTv() {
        cdn.override = HlsFixtures.longVod(cdn, total = 150)
        val started = System.currentTimeMillis()
        tv.onPlay = { uri ->
            watch(uri, bytesPerSecond = 300_000) { if (System.currentTimeMillis() - started > 15_000) throw java.io.IOException("me canso") }
            tvError()
        }
        val report = cast("largo.m3u8")
        report.assertDiagnosis("El video no le llegaba bien al TV")
    }

    /** Se ve un rato y el enlace vence: para el TV es un fin normal, pero hay que avisar. */
    @Test
    fun linkThatExpiresWhileWatching() {
        cdn.override = HlsFixtures.longVod(cdn, total = 150, expiresAt = 6)
        tv.onPlay = { uri ->
            watch(uri) { got -> if (got > 300_000) tv.state = "PLAYING" }
            Thread.sleep(500)
            tv.state = "STOPPED" // fin del stream = fin del video para el TV
        }
        val report = cast("largo.m3u8")
        assertEquals(PlaybackWatcher.STOPPED_ON_TV, report.result)
        assertTrue("tiene que avisar:\n${report.toText()}", report.failed)
        report.assertDiagnosis("La página dejó de mandar el video")
    }

    @Test
    fun movieThatEndsNormallyDoesNotAskForAttention() {
        tv.onPlay = { uri ->
            watch(uri) { got -> if (got > 300_000) tv.state = "PLAYING" }
            Thread.sleep(500)
            tv.state = "STOPPED"
        }
        val report = cast("ts/index.m3u8")
        assertEquals(PlaybackWatcher.STOPPED_ON_TV, report.result)
        assertFalse(report.toText(), report.failed)
    }
}
