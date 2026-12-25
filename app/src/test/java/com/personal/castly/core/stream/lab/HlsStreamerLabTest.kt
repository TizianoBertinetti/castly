package com.personal.castly.core.stream.lab

import com.personal.castly.core.sniffer.SplitStreams
import com.personal.castly.core.stream.HlsStreamer
import com.personal.castly.core.stream.UpstreamClient
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Laboratorio del convertidor HLS -> stream continuo: pasa HLS reales generados con ffmpeg por
 * HlsStreamer (el código de la app, sin Android) y revisa la salida como la vería un TV.
 * Se saltea si no hay ffmpeg. Las salidas quedan en app/build/hls-lab/out para abrirlas con VLC.
 */
class HlsStreamerLabTest {

    private val streamer = HlsStreamer(UpstreamClient())

    private fun convert(server: FixtureServer, path: String, startSec: Double = 0.0, name: String): File {
        val prepared = streamer.prepare(server.baseUrl + path, emptyMap())
        val out = ByteArrayOutputStream()
        streamer.streamTo(prepared, emptyMap(), out, AtomicBoolean(false), startSec)
        return File(outDir, name).apply { writeBytes(out.toByteArray()) }
    }

    /** Revisión común de una salida TS: con analizador propio + decodificación completa con ffmpeg. */
    private fun checkTs(file: File, note: String = ""): TsAnalyzer.Report {
        val report = TsAnalyzer.analyze(file.readBytes())
        val errors = HlsFixtures.decodeErrors(file)
        record(file.nameWithoutExtension, "$report; errores de decodificación=${errors.size}${errors.take(3)} $note")
        return report
    }

    private fun assertClean(report: TsAnalyzer.Report, file: File) {
        assertEquals("paquetes desalineados", 0, report.syncErrors)
        assertEquals("contadores de continuidad rotos: ${report.ccErrors}", 0, report.totalCcErrors)
        assertTrue("saltos de tiempo: ${report.jumps}", report.jumps.isEmpty())
        assertTrue("ffmpeg no pudo decodificar limpio", HlsFixtures.decodeErrors(file).isEmpty())
    }

    @Test
    fun vodTs() = withServer { server ->
        val file = convert(server, "ts/index.m3u8", name = "vod-ts.ts")
        val r = checkTs(file)
        assertTrue(r.hasVideo && r.hasAudio)
        assertTrue("duración ${r.durationSec}", r.durationSec > 11.5)
        assertClean(r, file)
    }

    @Test
    fun masterPicksBestVariantUpTo1080() = withServer { server ->
        val file = convert(server, "master/index.m3u8", name = "master.ts")
        val r = checkTs(file)
        assertTrue("debería pedir la de 360p", server.requests.any { it.startsWith("master/360/seg") })
        assertFalse("nunca debería pedir la 4K", server.requests.any { it.startsWith("master/2160") })
        assertClean(r, file)
    }

    @Test
    fun aes128WithSequenceIv() = withServer { server ->
        val file = convert(server, "aes/index.m3u8", name = "aes128.ts")
        val r = checkTs(file)
        assertEquals("la clave se pide una sola vez", 1, server.requests.count { it.endsWith("key.bin") })
        assertTrue(r.hasVideo && r.hasAudio && r.durationSec > 11.5)
        assertClean(r, file)
    }

    @Test
    fun byteRangeSingleFile() = withServer { server ->
        val file = convert(server, "byterange/index.m3u8", name = "byterange.ts")
        val r = checkTs(file)
        assertTrue(r.durationSec > 11.5)
        assertClean(r, file)
    }

    @Test
    fun camouflagedSegmentsAreStripped() = withServer { server ->
        // CDN que antepone una cabecera PNG falsa a cada segmento .ts
        val fakePng = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10) + ByteArray(120) { 0x47 }
        server.override = { path ->
            if (path.startsWith("ts/seg")) FixtureServer.Response(200, fakePng + server.file(path), "image/png") else null
        }
        val file = convert(server, "ts/index.m3u8", name = "camuflado.ts")
        val r = checkTs(file)
        assertTrue(r.durationSec > 11.5)
        assertClean(r, file)
    }

    @Test
    fun seekStartsAtTheRightSegment() = withServer { server ->
        val full = TsAnalyzer.analyze(convert(server, "ts/index.m3u8", name = "seek-base.ts").readBytes())
        val file = convert(server, "ts/index.m3u8", startSec = 7.0, name = "seek-7s.ts")
        val r = checkTs(file)
        val offset = r.startSec("video")!! - full.startSec("video")!!
        assertEquals("arranca en el segmento de 6 s", 6.0, offset, 0.1)
        assertClean(r, file)
    }

    @Test
    fun transientErrorsAreRetriedAndDeadSegmentsSkipped() = withServer { server ->
        val flaky = AtomicInteger()
        server.override = { path ->
            when (path) {
                "ts/seg001.ts" -> if (flaky.incrementAndGet() <= 2) FixtureServer.Response(403, ByteArray(0)) else null
                "ts/seg003.ts" -> FixtureServer.Response(404, ByteArray(0))
                else -> null
            }
        }
        val file = convert(server, "ts/index.m3u8", name = "fallas.ts")
        val r = checkTs(file, "(seg001 falla 2 veces, seg003 muerto)")
        assertEquals(3, server.requests.count { it == "ts/seg001.ts" })
        assertTrue("sigue hasta el final pese al segmento muerto", r.durationSec > 9.5)
        assertEquals(0, r.syncErrors)
    }

    /**
     * Vivo simulado: aparece un segmento nuevo por segundo y la ventana tiene 4. [sequenceAt] da el
     * número de secuencia del primer segmento de la ventana; [failAt] hace fallar la recarga.
     */
    private fun runLive(
        server: FixtureServer,
        seconds: Long,
        name: String,
        sequenceAt: (elapsedMs: Long, firstIndex: Int) -> Int = { _, first -> first },
        failAt: (elapsedMs: Long) -> Boolean = { false }
    ): Pair<File, List<String>> {
        val segs = HlsFixtures.segmentsOf("live")
        val window = 4
        val t0 = System.currentTimeMillis()
        server.override = { path ->
            val elapsed = System.currentTimeMillis() - t0
            if (path == "live/index.m3u8" && failAt(elapsed)) {
                FixtureServer.Response(503, "caído".toByteArray(), "text/plain")
            } else if (path == "live/index.m3u8") {
                val head = minOf(segs.size, window + (elapsed / 1000).toInt())
                val text = buildString {
                    appendLine("#EXTM3U"); appendLine("#EXT-X-TARGETDURATION:2")
                    appendLine("#EXT-X-MEDIA-SEQUENCE:${sequenceAt(elapsed, head - window)}")
                    for (i in head - window until head) { appendLine("#EXTINF:2.0,"); appendLine(segs[i]) }
                }
                FixtureServer.Response(200, text.toByteArray(), "application/vnd.apple.mpegurl")
            } else null
        }
        val prepared = streamer.prepare(server.baseUrl + "live/index.m3u8", emptyMap())
        val out = ByteArrayOutputStream()
        val cancelled = AtomicBoolean(false)
        val worker = thread { streamer.streamTo(prepared, emptyMap(), out, cancelled) }
        Thread.sleep(seconds * 1000)
        cancelled.set(true)
        worker.join(5_000)
        val file = File(outDir, name).apply { writeBytes(out.toByteArray()) }
        return file to server.requests.filter { it.startsWith("live/seg") }
    }

    @Test
    fun liveFollowsTheSlidingWindow() = withServer { server ->
        val (file, fetched) = runLive(server, 7, "vivo.ts")
        val r = checkTs(file, "(7 s de vivo)")
        assertEquals("sin segmentos repetidos", fetched.size, fetched.toSet().size)
        assertTrue("siguió bajando segmentos nuevos: $fetched", fetched.size >= 8)
        assertClean(r, file)
    }

    @Test
    fun liveSurvivesPlaylistReloadErrors() = withServer { server ->
        // El CDN contesta 503 al playlist durante un segundo y medio: antes eso cortaba la transmisión
        val (file, fetched) = runLive(server, 9, "vivo-recarga-caida.ts", failAt = { it in 2_000..3_500 })
        val r = checkTs(file, "(playlist caído de 2 a 3,5 s)")
        assertEquals("sin segmentos repetidos", fetched.size, fetched.toSet().size)
        assertTrue("siguió después de la caída: $fetched", fetched.size >= 9)
        assertClean(r, file)
    }

    @Test
    fun liveSurvivesASequenceReset() = withServer { server ->
        // A los 3 s el origen reinicia la numeración (de 100+ pasa a 0+)
        val (file, fetched) = runLive(server, 9, "vivo-reinicio.ts",
            sequenceAt = { elapsed, first -> if (elapsed < 3_000) 100 + first else first })
        val r = checkTs(file, "(numeración reiniciada a los 3 s)")
        assertTrue("siguió bajando después del reinicio: $fetched", fetched.any { it.endsWith(HlsFixtures.segmentsOf("live")[9]) })
        assertEquals("paquetes desalineados", 0, r.syncErrors)
        assertTrue("sin saltos para atrás: ${r.jumps}", r.jumps.isEmpty())
    }

    // ── CDN lento o que se traba (sololatino: Kodi cortó por timeout y el audio quedó desfasado) ──

    /** Playlist VOD armado a mano con segmentos de las fixtures, servido en [path]. */
    private fun virtualPlaylist(server: FixtureServer, path: String, segments: List<String>, extra: (String) -> FixtureServer.Response? = { null }) {
        val text = buildString {
            appendLine("#EXTM3U"); appendLine("#EXT-X-TARGETDURATION:2"); appendLine("#EXT-X-MEDIA-SEQUENCE:0")
            segments.forEach { if (it == DISCONTINUITY) appendLine(it) else { appendLine("#EXTINF:2.0,"); appendLine(it) } }
            appendLine("#EXT-X-ENDLIST")
        }
        server.override = { p -> if (p == path) FixtureServer.Response(200, text.toByteArray(), "application/vnd.apple.mpegurl") else extra(p) }
    }

    @Test
    fun segmentsDownloadInParallel() = withServer { server ->
        val segs = HlsFixtures.segmentsOf("live").take(9).map { "live/$it" }
        virtualPlaylist(server, "lento.m3u8", segs) { path ->
            if (path.startsWith("live/seg")) { Thread.sleep(700); null } else null
        }
        val start = System.currentTimeMillis()
        val file = convert(server, "lento.m3u8", name = "cdn-lento.ts")
        val ms = System.currentTimeMillis() - start
        val r = checkTs(file, "(9 segmentos de 700 ms cada uno: $ms ms)")
        assertTrue("de a uno serían 6,3 s; tardó $ms ms", ms < 4_500)
        assertClean(r, file)
    }

    @Test
    fun keepsTheTvConnectedWhileTheCdnStalls() = withServer { server ->
        val segs = HlsFixtures.segmentsOf("live").take(6).map { "live/$it" }
        virtualPlaylist(server, "trabado.m3u8", segs) { path ->
            if (path == segs[3]) { Thread.sleep(5_000); null } else null
        }
        val file = convert(server, "trabado.m3u8", name = "cdn-trabado.ts")
        val bytes = file.readBytes()
        val nulls = (0 until bytes.size / 188).count { i -> bytes[i * 188 + 1] == 0x1F.toByte() && bytes[i * 188 + 2] == 0xFF.toByte() }
        val r = checkTs(file, "(segmento 3 tarda 5 s; $nulls paquetes nulos de espera)")
        assertTrue("debería mandar paquetes nulos mientras espera", nulls >= 4)
        assertClean(r, file)
    }

    @Test
    fun unannouncedTimestampResetIsSmoothed() = withServer { server ->
        // El mismo contenido dos veces, sin EXT-X-DISCONTINUITY: los tiempos vuelven atrás de golpe
        val segs = HlsFixtures.segmentsOf("ts").map { "ts/$it" }
        virtualPlaylist(server, "repetido.m3u8", segs + segs)
        val file = convert(server, "repetido.m3u8", name = "tiempos-reiniciados.ts")
        val r = checkTs(file, "(dos veces el mismo VOD sin avisar la discontinuidad)")
        assertTrue("duración ${r.durationSec}", r.durationSec > 23)
        assertClean(r, file)
    }

    @Test
    fun adBreakWithoutDiscontinuityTag() = withServer { server ->
        val original = String(server.file("discontinuity.m3u8"))
        val stripped = original.lines().filterNot { it.startsWith("#EXT-X-DISCONTINUITY") }.joinToString("\n")
        server.override = { p -> if (p == "sin-tag.m3u8") FixtureServer.Response(200, stripped.toByteArray(), "application/vnd.apple.mpegurl") else null }
        val file = convert(server, "sin-tag.m3u8", name = "publicidad-sin-tag.ts")
        val r = checkTs(file, "(publicidad insertada sin EXT-X-DISCONTINUITY)")
        assertTrue("se cortó en la publicidad: ${r.durationSec}", r.durationSec > 15)
        assertClean(r, file)
    }

    @Test
    fun reconnectWithRangeResumesAtTheExactByte() = withServer { server ->
        val prepared = streamer.prepare(server.baseUrl + "ts/index.m3u8", emptyMap())
        val index = HlsStreamer.ResumeIndex()
        val full = ByteArrayOutputStream().also { streamer.streamTo(prepared, emptyMap(), it, AtomicBoolean(false), resumeIndex = index) }.toByteArray()
        for (from in listOf(188L * 1000 + 57, full.size / 2L, full.size - 1000L)) {
            val resumed = ByteArrayOutputStream().also {
                streamer.streamTo(prepared, emptyMap(), it, AtomicBoolean(false), resumeIndex = index, fromByte = from)
            }.toByteArray()
            assertTrue("desde el byte $from no coincide", full.copyOfRange(from.toInt(), full.size).contentEquals(resumed))
        }
        record("retomar", "Range en 3 posiciones de ${full.size} bytes: idéntico al original")
    }

    /** fMP4 (CMAF) se pasa a MPEG-TS: es lo que abren todos los TVs. */
    @Test
    fun fragmentedMp4BecomesTs() = withServer { server ->
        val file = convert(server, "fmp4/index.m3u8", name = "fmp4.ts")
        val r = checkTs(file)
        assertTrue(r.hasVideo && r.hasAudio)
        assertTrue("duración ${r.durationSec}", r.durationSec > 11.5)
        assertInSync(r)
        assertClean(r, file)
    }

    /** Audio y video no pueden arrancar separados más que un cuadro de audio o dos. */
    private fun assertInSync(r: TsAnalyzer.Report, toleranceSec: Double = 0.15) {
        val drift = r.startSec("audio")!! - r.startSec("video")!!
        assertTrue("audio y video desfasados %.3f s".format(drift), kotlin.math.abs(drift) < toleranceSec)
        // También el final: si el audio se corta a mitad, la tele queda muda. Margen ancho: un PES agrupa varios cuadros
        fun endSec(kind: String) = r.lastTimeSec.getValue(r.tracks.first { it.kind == kind }.pid)
        val tail = endSec("audio") - endSec("video")
        assertTrue("el audio termina a %.3f s del video".format(tail), kotlin.math.abs(tail) < 0.5)
    }

    // ── Casos de sitios reales que antes fallaban ─────────────────────────────

    @Test
    fun adBreakWithDiscontinuity() = withServer { server ->
        val file = convert(server, "discontinuity.m3u8", name = "publicidad.ts")
        val r = checkTs(file, "(2 seg de contenido + 2 de publicidad + 4 de contenido)")
        assertTrue("se cortó en la publicidad: ${r.durationSec}", r.durationSec > 15)
        assertClean(r, file)
    }

    @Test
    fun separateAudioTrack() = withServer { server ->
        val file = convert(server, "separate/index.m3u8", name = "audio-separado.ts")
        val r = checkTs(file)
        assertTrue("el TV recibe video sin sonido", r.hasAudio)
        assertTrue(r.hasVideo)
        assertTrue("duración ${r.durationSec}", r.durationSec > 11.5)
        assertInSync(r)
        assertClean(r, file)
    }

    @Test
    fun separateAudioFollowsASeek() = withServer { server ->
        val file = convert(server, "separate/index.m3u8", startSec = 7.0, name = "audio-separado-salto.ts")
        val r = checkTs(file)
        assertTrue(r.hasAudio && r.hasVideo)
        assertTrue("arranca en el segmento de 6 s: dura ${r.durationSec}", r.durationSec in 5.0..6.5)
        assertInSync(r)
        assertClean(r, file)
    }

    @Test
    fun packedAacAudio() = withServer { server ->
        val file = convert(server, "packed/index.m3u8", name = "audio-empaquetado.ts")
        val r = checkTs(file)
        assertTrue("el TV recibe video sin sonido", r.hasAudio)
        assertTrue(r.durationSec > 11.5)
        assertInSync(r, toleranceSec = 0.1)
        assertClean(r, file)
    }

    /** CMAF con el audio en otro playlist, como Vimeo y muchos CDNs nuevos. */
    @Test
    fun cmafWithSeparateAudio() = withServer { server ->
        val file = convert(server, "cmaf/index.m3u8", name = "cmaf-audio-separado.ts")
        val r = checkTs(file)
        assertTrue(r.hasVideo && r.hasAudio)
        assertTrue(r.durationSec > 11.5)
        assertInSync(r)
        assertClean(r, file)
    }

    /** Como YouTube en 720p/1080p: video y audio en dos MP4 con sidx, pedidos por byte ranges. */
    @Test
    fun youtubeStyleSplitStreams() = withServer { server ->
        val (video, audio) = HlsFixtures.dashParts
        val split = SplitStreams(
            SplitStreams.Part(server.baseUrl + video.file, video.init, video.index),
            SplitStreams.Part(server.baseUrl + audio.file, audio.init, audio.index)
        )
        val prepared = streamer.prepareSplit(split, emptyMap())
        assertTrue("el índice debería dar varios segmentos: ${prepared.playlist.segments.size}", prepared.playlist.segments.size >= 5)
        assertEquals(12.0, prepared.playlist.totalDurationSec, 0.3)

        fun stream(startSec: Double, name: String): File {
            val out = ByteArrayOutputStream()
            streamer.streamTo(prepared, emptyMap(), out, AtomicBoolean(false), startSec)
            return File(outDir, name).apply { writeBytes(out.toByteArray()) }
        }
        val full = stream(0.0, "youtube-separado.ts")
        val r = checkTs(full)
        assertTrue(r.hasVideo && r.hasAudio)
        assertTrue("duración ${r.durationSec}", r.durationSec > 11.5)
        assertInSync(r)
        assertClean(r, full)

        val jumped = stream(7.0, "youtube-separado-salto.ts")
        val j = checkTs(jumped)
        assertEquals("arranca en el fragmento de 6 s", 6.0, j.startSec("video")!! - r.startSec("video")!!, 0.1)
        assertInSync(j)
        assertClean(j, jumped)
    }

    /** Manifiesto MPEG-DASH (.mpd) SegmentBase + sidx con video y audio separados remuxados a TS. */
    @Test
    fun dashMpdSegmentBaseVideoPlusAudioAndSeek() = withServer { server ->
        val (video, audio) = HlsFixtures.dashParts
        val mpd = """
            <?xml version="1.0" encoding="utf-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT12S">
              <Period duration="PT12S">
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation id="v180" bandwidth="1500000" width="320" height="180" codecs="avc1.640015">
                    <BaseURL>${server.baseUrl}${video.file}</BaseURL>
                    <SegmentBase indexRange="${video.index.first}-${video.index.last}">
                      <Initialization range="${video.init.first}-${video.init.last}"/>
                    </SegmentBase>
                  </Representation>
                </AdaptationSet>
                <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="es">
                  <Label>Español</Label>
                  <Representation id="a64" bandwidth="64000" codecs="mp4a.40.2">
                    <BaseURL>${server.baseUrl}${audio.file}</BaseURL>
                    <SegmentBase indexRange="${audio.index.first}-${audio.index.last}">
                      <Initialization range="${audio.init.first}-${audio.init.last}"/>
                    </SegmentBase>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        server.override = { p ->
            if (p == "manifest.mpd") FixtureServer.Response(200, mpd.toByteArray(), "application/dash+xml")
            else null
        }

        val mpdUrl = server.baseUrl + "manifest.mpd"
        val options = streamer.options(mpdUrl, emptyMap())
        assertEquals(listOf(180), options.heights)

        val prepared = streamer.prepareDash(mpdUrl, emptyMap())
        assertTrue(prepared.outputsTs)
        assertTrue(prepared.playlist.segments.size >= 5)

        fun stream(startSec: Double, name: String): File {
            val out = ByteArrayOutputStream()
            streamer.streamTo(prepared, emptyMap(), out, AtomicBoolean(false), startSec)
            return File(outDir, name).apply { writeBytes(out.toByteArray()) }
        }
        val full = stream(0.0, "dash-mpd.ts")
        val r = checkTs(full)
        assertTrue(r.hasVideo && r.hasAudio)
        assertTrue("duración ${r.durationSec}", r.durationSec > 11.5)
        assertInSync(r)
        assertClean(r, full)

        val jumped = stream(7.0, "dash-mpd-salto.ts")
        val j = checkTs(jumped)
        assertEquals(6.0, j.startSec("video")!! - r.startSec("video")!!, 0.1)
        assertInSync(j)
        assertClean(j, jumped)
    }

    @Test
    fun sampleAesFailsClearly() = withServer { server ->
        // Lo correcto es que prepare() falle (y la app avise) en vez de mandar un stream vacío
        val result = runCatching { convert(server, "sampleaes.m3u8", name = "sample-aes.ts") }
        record("sample-aes", result.fold({ "stream de ${it.length()} bytes (no falló)" }, { "falló: ${it.message}" }))
        assertTrue("debería fallar en prepare con un error claro", result.isFailure)
    }

    private fun withServer(block: (FixtureServer) -> Unit) = FixtureServer(HlsFixtures.dir).use(block)

    companion object {
        private val outDir = File(HlsFixtures.labDir, "out")
        private const val DISCONTINUITY = "#EXT-X-DISCONTINUITY"
        private val results = java.util.concurrent.ConcurrentSkipListMap<String, String>()

        fun record(case: String, line: String) {
            results[case] = line
            println("[$case] $line")
        }

        @BeforeClass @JvmStatic
        fun setUp() {
            assumeTrue("ffmpeg no está instalado", HlsFixtures.ffmpeg != null && HlsFixtures.ffprobe != null)
            HlsFixtures.ensure()
            outDir.mkdirs()
        }

        @AfterClass @JvmStatic
        fun writeReport() {
            if (results.isEmpty()) return
            File(HlsFixtures.labDir, "report.md").writeText(
                "# Laboratorio HLS\n\n" + results.entries.joinToString("\n") { "- **${it.key}**: ${it.value}" } + "\n"
            )
        }
    }
}
