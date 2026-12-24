package com.personal.castly.cast

import com.personal.castly.core.resolver.PageVideoResolver
import com.personal.castly.core.sniffer.SplitStreams
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.SubtitleTrack
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.AudioOption
import com.personal.castly.core.stream.HlsMediaPlaylist
import com.personal.castly.core.stream.HlsRendition
import com.personal.castly.core.stream.HlsStreamer
import com.personal.castly.core.stream.HlsVariant
import com.personal.castly.core.stream.MediaStreamServer
import com.personal.castly.core.stream.StreamChoice
import com.personal.castly.core.stream.StreamOptions
import com.personal.castly.core.stream.StreamStats
import com.personal.castly.core.stream.SubtitleOption
import com.personal.castly.core.stream.convert.Conversion
import com.personal.castly.core.stream.Subtitles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

class CastStreamPreparerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private var storeScope: CoroutineScope? = null

    @After
    fun tearDown() {
        storeScope?.cancel()
    }

    private fun testDevice() = DiscoveredDevice(
        id = "tv-1",
        friendlyName = "Philips TV",
        manufacturer = "Philips",
        modelName = "43PFG5102",
        address = "192.168.1.50",
        locationUrl = "http://192.168.1.50:49153/description.xml",
        avTransportControlUrl = "http://192.168.1.50:49153/upnp/control/AVTransport1",
        renderingControlUrl = "http://192.168.1.50:49153/upnp/control/RenderingControl1"
    )

    private fun hlsSession(
        subtitles: List<HlsRendition> = emptyList(),
        audioSpanish: Boolean = false
    ): MediaStreamServer.Session {
        val playlist = HlsMediaPlaylist(
            targetDurationSec = 6.0,
            mediaSequence = 0,
            segments = emptyList(),
            endList = true,
            initSegmentUrl = null
        )
        val variant = HlsVariant(
            url = "https://cdn.example.com/720.m3u8",
            bandwidth = 2_000_000,
            height = 720,
            codecs = "avc1",
            audioGroup = null,
            audioSpanish = audioSpanish
        )
        return MediaStreamServer.Session(
            id = "sess-1",
            kind = MediaStreamServer.Kind.HLS_TS,
            sourceUrl = "https://cdn.example.com/master.m3u8",
            headers = emptyMap(),
            hls = HlsStreamer.Prepared(
                mediaPlaylistUrl = variant.url,
                playlist = playlist,
                variant = variant,
                subtitles = subtitles
            )
        )
    }

    private inner class FakeBackend : StreamBackend {
        var optionsCalls = 0
        var optionsResult: () -> StreamOptions = { StreamOptions() }
        val subtitleCalls = mutableListOf<String>()
        var subtitleResult: (String) -> List<Subtitles.Cue>? = { null }
        var prepareSplitResult: (() -> MediaStreamServer.Session)? = null
        var prepareHlsCalls = 0
        var lastHlsChoice: StreamChoice? = null
        var prepareDashCalls = 0
        var prepareProgressiveCalls = 0
        var prepareLocalFileCalls = 0
        var isDashResult = false

        override fun options(url: String, headers: Map<String, String>): StreamOptions {
            optionsCalls++
            return optionsResult()
        }

        override fun prepareSplit(split: SplitStreams, headers: Map<String, String>, stats: StreamStats, conversion: Conversion) =
            prepareSplitResult?.invoke() ?: error("no usado")

        override fun prepareLocalFile(uri: String, stats: StreamStats): MediaStreamServer.Session {
            prepareLocalFileCalls++
            return MediaStreamServer.Session("local", MediaStreamServer.Kind.LOCAL_FILE, uri, emptyMap(), contentType = "video/mp4")
        }

        override fun prepareProgressive(url: String, headers: Map<String, String>, stats: StreamStats): MediaStreamServer.Session {
            prepareProgressiveCalls++
            return MediaStreamServer.Session("prog", MediaStreamServer.Kind.PROGRESSIVE, url, headers)
        }

        override fun prepareWebSocket(url: String, headers: Map<String, String>, stats: StreamStats) =
            error("no usado")

        override fun prepareHls(
            url: String,
            headers: Map<String, String>,
            stats: StreamStats,
            choice: StreamChoice
        ): MediaStreamServer.Session {
            prepareHlsCalls++
            lastHlsChoice = choice
            return hlsSession()
        }

        override fun prepareDash(
            url: String,
            headers: Map<String, String>,
            stats: StreamStats,
            choice: StreamChoice
        ): MediaStreamServer.Session {
            prepareDashCalls++
            return hlsSession()
        }

        override fun isHlsPlaylist(url: String, headers: Map<String, String>) = false
        override fun isDashManifest(url: String, headers: Map<String, String>) = isDashResult

        override fun loadSubtitles(url: String, headers: Map<String, String>, cancelled: () -> Boolean): List<Subtitles.Cue>? {
            subtitleCalls += url
            return subtitleResult(url)
        }

        override fun resolveSite(pageUrl: String): PageVideoResolver.Site? = resolveSiteResult(pageUrl)
        override suspend fun resolvePage(pageUrl: String): PageVideoResolver.Resolution {
            resolvePageCalls++
            return resolvePageResult(pageUrl)
        }

        var resolvePageCalls = 0
        var resolveSiteResult: (String) -> PageVideoResolver.Site? = { null }
        var resolvePageResult: suspend (String) -> PageVideoResolver.Resolution = {
            PageVideoResolver.Resolution.Failed("no")
        }
    }

    @Test
    fun `upstreamHeaders sintetiza UA Referer Origin con fallback y respeta headers existentes`() {
        val preparer = CastStreamPreparer(FakeBackend())

        // Subframe y URL con puerto explícito
        val fromPage = preparer.upstreamHeaders(
            userAgent = "Chrome/130",
            video = VideoUrl(
                url = "https://cdn.example.com/v.m3u8",
                type = StreamType.HLS,
                sourceFrame = "subframe",
                pageUrl = "https://sitio.example.com:8443/ver/1?q=hola|mundo"
            )
        )
        assertEquals("Chrome/130", fromPage["User-Agent"])
        assertEquals("https://sitio.example.com:8443/ver/1?q=hola|mundo", fromPage["Referer"])
        assertEquals("https://sitio.example.com:8443", fromPage["Origin"])

        // sourceFrame HTTP tiene prioridad sobre pageUrl
        val fromFrame = preparer.upstreamHeaders(
            userAgent = "Chrome/130",
            video = VideoUrl(
                url = "https://cdn.example.com/v.m3u8",
                type = StreamType.HLS,
                sourceFrame = "https://player.example.net/embed/99",
                pageUrl = "https://sitio.example.com/ver/1"
            )
        )
        assertEquals("https://player.example.net/embed/99", fromFrame["Referer"])
        assertEquals("https://player.example.net", fromFrame["Origin"])

        // No sobrescribe headers existentes ignorando mayúsculas
        val preserved = preparer.upstreamHeaders(
            userAgent = "Chrome/130",
            video = VideoUrl(
                url = "https://cdn.example.com/v.m3u8",
                type = StreamType.HLS,
                pageUrl = "https://sitio.example.com/ver/1",
                headers = mapOf(
                    "user-agent" to "CustomUA",
                    "REFERER" to "https://otro.example.com/",
                    "Origin" to "https://otro.example.com"
                )
            )
        )
        assertEquals("CustomUA", preserved["user-agent"])
        assertEquals("https://otro.example.com/", preserved["REFERER"])
        assertEquals("https://otro.example.com", preserved["Origin"])
        assertNull(preserved["User-Agent"])
        assertNull(preserved["Referer"])
    }

    @Test
    fun `probeOptions cachea 60 segundos y fusiona subtitulos en espanol de la pagina`() {
        val now = AtomicLong(1_000L)
        val backend = FakeBackend().apply {
            optionsResult = { StreamOptions(heights = listOf(1080, 720), hasSpanishSubtitles = false) }
        }
        val preparer = CastStreamPreparer(backend, clock = { now.get() })
        val video = VideoUrl(
            url = "https://cdn.example.com/master.m3u8",
            type = StreamType.HLS,
            subtitles = listOf(SubtitleTrack("https://cdn.example.com/es.vtt", language = "es-419"))
        )

        val first = preparer.probeOptions(video, "UA")
        assertEquals(1, backend.optionsCalls)
        assertEquals(listOf(1080, 720), first.heights)
        assertTrue(first.hasSpanishSubtitles)

        now.addAndGet(30_000L)
        val cached = preparer.probeOptions(video, "UA")
        assertEquals(1, backend.optionsCalls)
        assertTrue(cached.hasSpanishSubtitles)

        now.addAndGet(CastStreamPreparer.PROBE_CACHE_MS)
        preparer.probeOptions(video, "UA")
        assertEquals(2, backend.optionsCalls)
    }

    @Test
    fun `loadSubtitles respeta audio en espanol prioridad max intentos y cancelacion`() {
        val backend = FakeBackend()
        val preparer = CastStreamPreparer(backend)
        val cue = listOf(Subtitles.Cue(0L, 1_000L, "Hola"))

        // Con audio en español en HLS omite los subtítulos del HLS, pero prueba los de la página
        val hlsSpanish = hlsSession(
            audioSpanish = true,
            subtitles = listOf(HlsRendition("SUBTITLES", "subs", "Español", "es", false, "https://cdn/hls-es.vtt"))
        )
        backend.subtitleResult = { null }
        assertNull(
            preparer.loadSubtitles(
                video = VideoUrl("https://cdn/m.m3u8", StreamType.HLS),
                stream = hlsSpanish,
                headers = emptyMap(),
                choice = StreamChoice(),
                subtitlesEnabledDefault = true
            )
        )
        assertTrue(backend.subtitleCalls.isEmpty())

        // Prioriza latino (pref 3) por sobre español genérico (pref 2), ignora inglés (pref 0) y corta en 2 intentos
        backend.subtitleCalls.clear()
        val candidates = listOf(
            HlsRendition("SUBTITLES", "s", "English", "en", true, "https://cdn/en.vtt"),
            HlsRendition("SUBTITLES", "s", "Español España", "es", false, "https://cdn/es.vtt"),
            HlsRendition("SUBTITLES", "s", "Español Latino", "es-419", false, "https://cdn/lat.vtt"),
            HlsRendition("SUBTITLES", "s", "Castellano 3", "es-es", false, "https://cdn/es3.vtt")
        )
        backend.subtitleResult = { url -> if (url == "https://cdn/es.vtt") cue else throw IOException("404") }
        val chosen = preparer.loadSubtitles(
            video = VideoUrl("https://cdn/m.m3u8", StreamType.HLS),
            stream = hlsSession(subtitles = candidates, audioSpanish = false),
            headers = emptyMap(),
            choice = StreamChoice(subtitles = true),
            subtitlesEnabledDefault = false
        )
        assertEquals(listOf("https://cdn/lat.vtt", "https://cdn/es.vtt"), backend.subtitleCalls)
        assertEquals("https://cdn/es.vtt", chosen?.source)
        assertEquals("es", chosen?.language)

        // Con audio en español pero elección explícita de subtítulos sí intenta cargar subtítulos del HLS (B4-35)
        backend.subtitleCalls.clear()
        backend.subtitleResult = { cue }
        val forcedWithSpanishAudio = preparer.loadSubtitles(
            video = VideoUrl("https://cdn/m.m3u8", StreamType.HLS),
            stream = hlsSpanish,
            headers = emptyMap(),
            choice = StreamChoice(subtitles = true),
            subtitlesEnabledDefault = false
        )
        assertEquals(listOf("https://cdn/hls-es.vtt"), backend.subtitleCalls)
        assertEquals("https://cdn/hls-es.vtt", forcedWithSpanishAudio?.source)

        // Lo recordado de la serie llega solo con el nombre de la pista: se usa la de este capítulo
        backend.subtitleCalls.clear()
        val byName = preparer.loadSubtitles(
            video = VideoUrl("https://cdn/m.m3u8", StreamType.HLS),
            stream = hlsSession(subtitles = candidates, audioSpanish = false),
            headers = emptyMap(),
            choice = StreamChoice(subtitles = true, subtitleLabel = "English", subtitleOffsetMs = 500L),
            subtitlesEnabledDefault = false
        )
        assertEquals(listOf("https://cdn/en.vtt"), backend.subtitleCalls)
        assertEquals(500L, byName?.shiftMs)

        // Si cancelan antes o en medio, no descarga
        backend.subtitleCalls.clear()
        assertNull(
            preparer.loadSubtitles(
                video = VideoUrl("https://cdn/m.m3u8", StreamType.HLS),
                stream = hlsSession(subtitles = candidates, audioSpanish = false),
                headers = emptyMap(),
                choice = StreamChoice(subtitles = true),
                subtitlesEnabledDefault = true,
                cancelled = { true }
            )
        )
        assertTrue(backend.subtitleCalls.isEmpty())
    }

    @Test
    fun `unos subtitulos sin idioma se reconocen por el texto y se mandan solo si estan en español`() {
        val backend = FakeBackend()
        val preparer = CastStreamPreparer(backend)
        fun cues(text: String) = List(8) { Subtitles.Cue(it * 1_000L, it * 1_000L + 900, text) }
        backend.subtitleResult = { url ->
            if ("8841" in url) cues("No sé qué es lo que está pasando, pero los demás ya se fueron") else cues("I don't know what you are talking about, and that is it")
        }
        val video = VideoUrl(
            "https://cdn/m.m3u8", StreamType.HLS,
            subtitles = listOf(SubtitleTrack("https://cdn/8840.vtt"), SubtitleTrack("https://cdn/8841.vtt"))
        )
        fun load(choice: StreamChoice, audioSpanish: Boolean) = preparer.loadSubtitles(
            video = video, stream = hlsSession(audioSpanish = audioSpanish, subtitles = emptyList()),
            headers = emptyMap(), choice = choice, subtitlesEnabledDefault = true
        )
        val chosen = load(StreamChoice(), audioSpanish = false)
        assertEquals("https://cdn/8841.vtt", chosen?.source)
        assertEquals("es", chosen?.language)
        // Ya se sabe el idioma y el texto quedó guardado: la segunda vez no se baja nada
        backend.subtitleCalls.clear()
        assertEquals("https://cdn/8841.vtt", load(StreamChoice(), audioSpanish = false)?.source)
        assertTrue(backend.subtitleCalls.isEmpty())
        // Con el audio en español no hace falta ni mirarlos
        backend.subtitleCalls.clear()
        assertNull(load(StreamChoice(), audioSpanish = true))
        assertTrue(backend.subtitleCalls.isEmpty())
    }

    @Test
    fun `CastReportStore guarda de forma atomica FIFO sin sobrescribir cerrados`() {
        val dir = tmp.newFolder("reports")
        val store = CastReportStore(
            filesDirProvider = { dir },
            phoneInfoProvider = { listOf("Celular: Test") }
        )

        val video = VideoUrl("https://cdn.example.com/v.m3u8", StreamType.HLS, title = "Partido")
        val report = store.open(testDevice(), video) { 1_000L }
        report.step("Video listo")
        val closedText = store.close(report, CastReport.STOPPED_BY_USER)
        // Cerrar un reporte ya cerrado no cambia su resultado (B4-36)
        val duplicateClose = store.close(report, PlaybackWatcher.LOST)
        assertEquals(closedText, duplicateClose)
        store.flushForTest()

        val savedFile = File(dir, CastReportStore.REPORT_FILE)
        assertTrue(savedFile.isFile)
        assertEquals(closedText, savedFile.readText())
        val leftovers = dir.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue("No deben quedar temporales: $leftovers", leftovers.isEmpty())

        // Escrituras rápidas en serie respetan orden FIFO y la última gana (B4-36)
        var lastClosed: String? = null
        repeat(15) { i ->
            val r = store.open(testDevice(), video.copy(title = "Video #$i")) { 2_000L + i }
            lastClosed = store.close(r, CastReport.STOPPED_BY_USER)
        }
        assertTrue(lastClosed != null)
        store.flushForTest()
        assertEquals(lastClosed, savedFile.readText())

        val reloaded = CastReportStore(filesDirProvider = { dir }, phoneInfoProvider = { emptyList() })
        assertEquals(lastClosed, reloaded.text())
    }

    @Test
    fun `borrar datos de navegacion olvida el informe guardado y el que esta en curso`() {
        val dir = tmp.newFolder("reports-clear")
        val store = CastReportStore(filesDirProvider = { dir }, phoneInfoProvider = { emptyList() })
        val video = VideoUrl("https://cdn.example.com/v.m3u8", StreamType.HLS, title = "Partido")
        val saved = File(dir, CastReportStore.REPORT_FILE)

        store.close(store.open(testDevice(), video) { 1_000L }, CastReport.STOPPED_BY_USER)
        store.clear()
        store.flushForTest()
        assertFalse(saved.exists())
        assertNull(store.text())

        // Borrado con un envío en curso: la sesión sigue teniendo su informe, pero al cerrarlo no se guarda
        val active = store.open(testDevice(), video) { 2_000L }
        store.clear()
        assertTrue(store.current === active)
        assertNull(store.text())
        store.close(active, CastReport.STOPPED_BY_USER)
        store.flushForTest()
        assertFalse(saved.exists())
        assertNull(store.text())

        // El envío siguiente se vuelve a guardar
        store.close(store.open(testDevice(), video) { 3_000L }, CastReport.STOPPED_BY_USER)
        store.flushForTest()
        assertTrue(saved.isFile)
    }

    @Test
    fun `split que falla en HLS cae a prepareHls y no a progressive`() {
        val backend = FakeBackend().apply {
            prepareSplitResult = { throw IllegalStateException("split fallo") }
        }
        val preparer = CastStreamPreparer(backend)
        val video = VideoUrl(
            url = "https://cdn.example.com/master.m3u8",
            type = StreamType.HLS,
            split = SplitStreams(
                video = SplitStreams.Part("https://cdn.example.com/1080.mp4", 0L..100L, 101L..200L, height = 1080),
                audio = SplitStreams.Part("https://cdn.example.com/audio.mp4", 0L..50L, 51L..100L, key = "en")
            )
        )
        val report = CastReportStore(
            filesDirProvider = { tmp.newFolder("split-hls-fallback") },
            phoneInfoProvider = { emptyList() }
        ).open(testDevice(), video)

        val (session, height) = preparer.prepareStream(
            video = video,
            headers = emptyMap(),
            choice = StreamChoice(),
            autoCapHeight = null,
            report = report
        )

        assertEquals(1, backend.prepareHlsCalls)
        assertEquals("el respaldo sigue en el idioma original", "en", backend.lastHlsChoice?.audioKey)
        assertEquals(0, backend.prepareProgressiveCalls)
        assertEquals(MediaStreamServer.Kind.HLS_TS, session.kind)
        assertEquals(720, height)
    }

    @Test
    fun `DASH mpd y manifiesto por contenido sondean opciones y preparan con prepareDash`() {
        val backend = FakeBackend().apply {
            optionsResult = { StreamOptions(heights = listOf(1080, 720), audios = listOf(AudioOption("es", "Español"), AudioOption("en", "Inglés"))) }
            isDashResult = true
        }
        val preparer = CastStreamPreparer(backend)
        val mpdVideo = VideoUrl("https://cdn.example.com/live/stream.mpd", StreamType.DASH, title = "DASH")
        val probed = preparer.probeOptions(mpdVideo, "Chrome/130")
        assertEquals(1, backend.optionsCalls)
        assertEquals(listOf(1080, 720), probed.heights)

        val report = CastReportStore(
            filesDirProvider = { tmp.newFolder("dash-prep") },
            phoneInfoProvider = { emptyList() }
        ).open(testDevice(), mpdVideo)
        val (_, height) = preparer.prepareStream(mpdVideo, emptyMap(), StreamChoice(), null, report)
        assertEquals(1, backend.prepareDashCalls)
        assertEquals(720, height)

        // URL sin extensión detectada por contenido DASH (isDashManifest = true)
        val extlessVideo = VideoUrl("https://cdn.example.com/player/stream?id=9", StreamType.MP4)
        preparer.prepareStream(extlessVideo, emptyMap(), StreamChoice(), null, report)
        assertEquals(2, backend.prepareDashCalls)
        assertEquals(0, backend.prepareProgressiveCalls)
    }

    @Test
    fun `probeOptions fusiona subtitulos de pagina y manifiesto y loadSubtitles respeta seleccion explicita y offset`() {
        val backend = FakeBackend().apply {
            optionsResult = {
                StreamOptions(
                    heights = listOf(1080, 720),
                    hasSpanishSubtitles = true,
                    subtitles = listOf(
                        SubtitleOption("https://cdn/es.vtt", "Español", "https://cdn/es.vtt", "es"),
                        SubtitleOption("https://cdn/en.vtt", "English", "https://cdn/en.vtt", "en")
                    )
                )
            }
            subtitleResult = { listOf(Subtitles.Cue(2_000L, 4_000L, "Hello")) }
        }
        val preparer = CastStreamPreparer(backend)
        val video = VideoUrl(
            url = "https://cdn/master.m3u8",
            type = StreamType.HLS,
            subtitles = listOf(
                SubtitleTrack("https://cdn/fr.vtt", language = "fr", label = "Français"),
                SubtitleTrack("content://ignored-unpicked", language = "es", label = "Local ilegal")
            )
        )

        val opts = preparer.probeOptions(video, "UA")
        assertTrue(opts.hasSpanishSubtitles)
        assertEquals(
            listOf("https://cdn/fr.vtt", "https://cdn/es.vtt", "https://cdn/en.vtt"),
            opts.subtitles.map { it.url }
        )

        // Aunque el audio esté en español y las prefs apagadas, subtitleUrl explícito carga inglés + shiftMs
        val explicitTrack = preparer.loadSubtitles(
            video = video,
            stream = hlsSession(audioSpanish = true),
            headers = emptyMap(),
            choice = StreamChoice(subtitleUrl = "https://cdn/en.vtt", subtitleLabel = "English", subtitleOffsetMs = 1_500L),
            subtitlesEnabledDefault = false
        )
        assertEquals("https://cdn/en.vtt", explicitTrack?.source)
        assertEquals(1_500L, explicitTrack?.shiftMs)
        assertEquals(listOf("https://cdn/en.vtt"), backend.subtitleCalls)

        // Apagado explícito (subtitles = false) nunca carga ni siquiera con subtitleUrl
        backend.subtitleCalls.clear()
        assertNull(
            preparer.loadSubtitles(
                video = video,
                stream = hlsSession(audioSpanish = false),
                headers = emptyMap(),
                choice = StreamChoice(subtitles = false, subtitleUrl = "https://cdn/en.vtt", subtitleOffsetMs = 1_500L),
                subtitlesEnabledDefault = true
            )
        )
        assertTrue(backend.subtitleCalls.isEmpty())

        // En automático ignora URLs content:// no elegidas explícitamente
        assertNull(
            preparer.loadSubtitles(
                video = video,
                stream = hlsSession(audioSpanish = false),
                headers = emptyMap(),
                choice = StreamChoice(),
                subtitlesEnabledDefault = true
            )
        )
        assertTrue(backend.subtitleCalls.isEmpty())
    }

    @Test
    fun `content uri usa prepareLocalFile sin sondear HTTP y permite subtitulos locales`() {
        val backend = FakeBackend().apply {
            subtitleResult = { listOf(Subtitles.Cue(0L, 1_500L, "Sub local")) }
        }
        val preparer = CastStreamPreparer(backend)
        val localVideo = VideoUrl("content://media/external/video/42", StreamType.MP4, title = "Peli local")

        val opts = preparer.probeOptions(localVideo, "UA")
        assertEquals(0, backend.optionsCalls)
        assertTrue(opts.isEmpty)

        val report = CastReportStore(
            filesDirProvider = { tmp.newFolder("local-prep") },
            phoneInfoProvider = { emptyList() }
        ).open(testDevice(), localVideo)
        val (session, height) = preparer.prepareStream(localVideo, emptyMap(), StreamChoice(), null, report)
        assertEquals(1, backend.prepareLocalFileCalls)
        assertEquals(0, backend.prepareProgressiveCalls)
        assertEquals(MediaStreamServer.Kind.LOCAL_FILE, session.kind)
        assertNull(height)

        val track = preparer.loadSubtitles(
            video = localVideo,
            stream = session,
            headers = emptyMap(),
            choice = StreamChoice(subtitles = true, subtitleUrl = "content://subs/peli.srt", subtitleLabel = "peli.srt", subtitleOffsetMs = -500L),
            subtitlesEnabledDefault = false
        )
        assertEquals("content://subs/peli.srt", track?.source)
        assertEquals(-500L, track?.shiftMs)
    }

    @Test
    fun `probeOptionsForSheet resuelve la pagina desde historial o cola sin split y expone calidades y audios`() = runBlocking {
        fun part(height: Int? = null, key: String? = null, label: String? = null) =
            SplitStreams.Part("https://cdn.example/p$height$key", 0L..1L, 2L..3L, height, key, label)

        val resolvedSplit = SplitStreams(
            video = part(height = 1080),
            audio = part(key = "en", label = "Inglés"),
            videoOptions = listOf(part(height = 1080), part(height = 720), part(height = 480)),
            audioOptions = listOf(part(key = "en", label = "Inglés"), part(key = "es", label = "Español"))
        )
        val backend = FakeBackend().apply {
            resolveSiteResult = { PageVideoResolver.Site.VIMEO }
            resolvePageResult = {
                PageVideoResolver.Resolution.Found(
                    VideoUrl(
                        url = "https://cdn.example/muxed.mp4",
                        type = StreamType.MP4,
                        title = "Video YT",
                        pageUrl = "https://vimeo.com/76979871",
                        split = resolvedSplit,
                        subtitles = listOf(SubtitleTrack("https://cdn.example/es.vtt", "es", "Español"))
                    )
                )
            }
        }
        val preparer = CastStreamPreparer(backend)
        val fromHistory = VideoUrl(
            url = "https://cdn.example/expired.mp4",
            type = StreamType.MP4,
            title = "Video YT",
            pageUrl = "https://vimeo.com/76979871",
            split = null
        )

        val options = preparer.probeOptionsForSheet(fromHistory, "UA")
        assertEquals(1, backend.resolvePageCalls)
        assertEquals(listOf(1080, 720, 480), options.heights)
        assertEquals(listOf("en", "es"), options.audios.map { it.key })
        assertTrue(options.hasSpanishSubtitles)

        // Si ya trae split (viene del navegador), no vuelve a resolver la página
        val withSplit = fromHistory.copy(split = resolvedSplit)
        val directOptions = preparer.probeOptionsForSheet(withSplit, "UA")
        assertEquals(1, backend.resolvePageCalls)
        assertEquals(listOf(1080, 720, 480), directOptions.heights)
    }
}
