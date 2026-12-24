package com.personal.castly.core.stream.lab

import com.personal.castly.core.stream.HlsStreamer
import com.personal.castly.core.stream.LocalMediaSource
import com.personal.castly.core.stream.MediaStreamServer
import com.personal.castly.core.stream.StreamStats
import com.personal.castly.core.stream.Subtitles
import com.personal.castly.core.stream.UpstreamClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL

/** El servidor que ve el TV, por HTTP crudo como un TV: retomar con Range tras un corte. */
class MediaStreamServerTest {

    private lateinit var cdn: FixtureServer
    private lateinit var session: MediaStreamServer.Session
    private lateinit var path: String
    private var port = 0

    private class Reply(val status: Int, val headers: Map<String, String>, val body: ByteArray)

    @Before
    fun setUp() {
        assumeTrue("ffmpeg no está instalado", HlsFixtures.ffmpeg != null)
        HlsFixtures.ensure()
        cdn = FixtureServer(HlsFixtures.dir)
        port = MediaStreamServer.start(UpstreamClient())
        session = MediaStreamServer.prepareHls(cdn.baseUrl + "ts/index.m3u8", emptyMap())
        path = URL(MediaStreamServer.urlFor(session)).file
    }

    @After
    fun tearDown() {
        if (::cdn.isInitialized) cdn.close()
        MediaStreamServer.stop()
    }

    private fun request(method: String, range: String? = null): Reply = Socket().use { s ->
        s.connect(InetSocketAddress("127.0.0.1", port), 5_000)
        s.soTimeout = 30_000
        val head = "$method $path HTTP/1.1${CRLF}Host: tv${CRLF}getcontentFeatures.dlna.org: 1$CRLF" +
            (range?.let { "Range: $it$CRLF" } ?: "") + "Connection: close$CRLF$CRLF"
        s.getOutputStream().apply { write(head.toByteArray()); flush() }
        val input = s.getInputStream()
        val status = readLine(input).split(' ')[1].toInt()
        val headers = generateSequence { readLine(input).takeIf { it.isNotEmpty() } }
            .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        Reply(status, headers, input.readBytes())
    }

    private fun readLine(input: InputStream): String {
        val out = ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) out.write(c)
        }
        return out.toString(Charsets.ISO_8859_1.name())
    }

    @Test
    fun reconnectingTvResumesWherePlaybackWas() {
        val full = request("GET")
        assertEquals(200, full.status)
        assertTrue(full.body.size > 1_000_000)

        // Samsung pide "bytes=0-" en la primera conexión: es el stream entero, 200 como siempre
        assertEquals(200, request("GET", "bytes=0-").status)

        // Kodi tras cortarse: "bytes=N-" con N donde iba. Antes recibía 200 desde el principio y abandonaba.
        val from = full.body.size / 3
        val resumed = request("GET", "bytes=$from-")
        assertEquals(206, resumed.status)
        assertTrue(resumed.headers["content-range"].orEmpty(), resumed.headers["content-range"].orEmpty().startsWith("bytes $from-"))
        assertArrayEquals(full.body.copyOfRange(from, full.body.size), resumed.body)
    }

    /**
     * El Philips corta si en ~2 s no recibió suficiente video y reintenta; con un CDN lento cada
     * reintento volvía a bajar todo y nunca llegaba a tiempo (ESPN en AngulismoTV).
     */
    @Test
    fun tvRetriesGetTheVideoInstantly() {
        FixtureServer(HlsFixtures.dir).use { slowCdn -> retriesAgainst(slowCdn) }
    }

    private fun retriesAgainst(slowCdn: FixtureServer) {
        // CDN propio: la precarga de la sesión de setUp puede seguir bajando del otro y se contaría acá
        val downloads = java.util.concurrent.ConcurrentHashMap<String, Int>()
        slowCdn.override = { p ->
            if (p.endsWith(".ts")) {
                downloads.merge(p, 1, Int::plus)
                Thread.sleep(1_500)
            }
            null
        }
        val session = MediaStreamServer.prepareHls(slowCdn.baseUrl + "ts/index.m3u8", emptyMap())
        path = URL(MediaStreamServer.urlFor(session)).file
        // El TV se conecta recién después de SetAVTransportURI + Play. Sin este margen la cota de
        // abajo dependía de la velocidad de la máquina (fallaba en el runner de CI).
        Thread.sleep(1_000)

        val first = firstBodyByteMs()
        val retry = firstBodyByteMs()
        assertTrue("la primera conexión tardó $first ms (la precarga empieza al preparar)", first < 1_500)
        assertTrue("el reintento tardó $retry ms en recibir video", retry < 300)
        // El que se estaba bajando justo cuando el TV cortó se vuelve a pedir; los ya bajados, no
        assertEquals("el primer segmento se bajó de nuevo: $downloads", 1, downloads["ts/seg000.ts"])
        assertTrue("segmentos bajados más de una vez: $downloads", downloads.values.count { it > 1 } <= 1 && downloads.values.all { it <= 2 })
    }

    /** Conecta como el TV, espera el primer byte del video y corta (como hace el Philips). */
    private fun firstBodyByteMs(): Long = Socket().use { s ->
        val start = System.currentTimeMillis()
        s.connect(InetSocketAddress("127.0.0.1", port), 5_000)
        s.soTimeout = 30_000
        s.getOutputStream().apply { write("GET $path HTTP/1.1${CRLF}Host: tv$CRLF$CRLF".toByteArray()); flush() }
        val input = s.getInputStream()
        while (readLine(input).isNotEmpty()) Unit
        check(input.read() == 0x47) { "no empezó con un paquete TS" }
        System.currentTimeMillis() - start
    }

    /** Lo que ve el informe del cast: qué recibió el TV y cómo terminó cada conexión. */
    @Test
    fun tvRequestsGoToTheCastReport() {
        val full = request("GET", "bytes=0-")
        val connection = ended(session.stats, 1)
        assertEquals("GET", connection.method)
        assertEquals("bytes=0-", connection.range)
        assertEquals(full.body.size.toLong(), connection.bytes)
        assertEquals("se mandó todo lo que había", connection.end)
        assertTrue(connection.firstByteMs >= 0)
        assertTrue(session.stats.segmentsLoaded > 0)
        assertEquals(0, session.stats.totalSourceErrors)
    }

    @Test
    fun tvHangingUpIsToldApartFromCastlyCuttingTheStream() {
        cdn.override = { p -> if (p.endsWith(".ts")) Thread.sleep(300); null }
        session = MediaStreamServer.prepareHls(cdn.baseUrl + "ts/index.m3u8", emptyMap())
        path = URL(MediaStreamServer.urlFor(session)).file

        openAndRead(200_000).close() // el TV corta
        assertTrue(ended(session.stats, 1).end.orEmpty(), ended(session.stats, 1).end.orEmpty().startsWith("el TV cortó"))

        openAndRead(200_000).use { MediaStreamServer.cancelActiveStreams() } // Stop desde el celular
        assertTrue(ended(session.stats, 2).end.orEmpty(), ended(session.stats, 2).end.orEmpty().startsWith("la cortó Castly"))
    }

    /** Con segmentos de 8 MB, un TV que cortaba a la mitad figuraba con 0 B en el informe (S21+ con el TV falso). */
    @Test
    fun tvHangingUpMidSegmentStillCountsWhatItGot() {
        val streamer = HlsStreamer(UpstreamClient())
        val prepared = streamer.prepare(cdn.baseUrl + "ts/index.m3u8", emptyMap())
        val stats = StreamStats()
        val connection = stats.connect("GET", null, "TV")
        val limit = 100 * 1024
        val tv = object : java.io.OutputStream() {
            var received = 0
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (received + len > limit) throw java.io.IOException("Broken pipe")
                received += len
            }
        }
        val segment = cdn.file("ts/seg000.ts").size
        assertTrue("el segmento ($segment B) tiene que ser más grande que lo que lee el TV", segment > limit)
        runCatching { streamer.streamTo(prepared, emptyMap(), tv, java.util.concurrent.atomic.AtomicBoolean(false), connection = connection) }
        assertEquals(tv.received.toLong(), connection.bytes)
        assertTrue(connection.bytes > 0)
    }

    @Test
    fun pageRejectingTheVideoIsReported() {
        cdn.override = { p -> if (p == "peli.mp4") FixtureServer.Response(403, "prohibido".toByteArray(), "text/plain") else null }
        session = MediaStreamServer.prepareProgressive(cdn.baseUrl + "peli.mp4", emptyMap())
        path = URL(MediaStreamServer.urlFor(session)).file

        assertEquals(502, request("GET").status)
        assertEquals("502, la página respondió HTTP 403", ended(session.stats, 1).end)
        assertTrue(session.stats.sourceErrors.toString(), session.stats.sourceErrors.any { "HTTP 403" in it.second })
        assertTrue(session.stats.lastLoss != null)
    }

    /**
     * El enlace vence a mitad de la película: desde ahí todos los segmentos dan 403. Antes se
     * salteaban de a uno (3 intentos cada uno) mientras el TV recibía paquetes vacíos: minutos sin
     * video y al final un fin "normal", sin aviso.
     */
    @Test
    fun expiredLinkMidMovieEndsTheStreamQuickly() {
        cdn.override = HlsFixtures.longVod(cdn, total = 150, expiresAt = 6)
        session = MediaStreamServer.prepareHls(cdn.baseUrl + "largo.m3u8", emptyMap())
        path = URL(MediaStreamServer.urlFor(session)).file

        val start = System.currentTimeMillis()
        val got = Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", port), 5_000)
            s.soTimeout = 180_000
            s.getOutputStream().apply { write("GET $path HTTP/1.1${CRLF}Host: tv$CRLF$CRLF".toByteArray()); flush() }
            val input = s.getInputStream()
            while (readLine(input).isNotEmpty()) Unit
            input.readBytes()
        }
        val seconds = (System.currentTimeMillis() - start) / 1000.0
        val stats = session.stats
        assertTrue("el TV recibió el video de antes del vencimiento", got.size > 500_000)
        assertTrue("el stream tardó $seconds s en terminar (${stats.segmentsDropped} segmentos perdidos)", seconds < 15)
        assertTrue("perdió ${stats.segmentsDropped} segmentos antes de cortar", stats.segmentsDropped < 10)
        assertTrue("el informe tiene que saber que la página cortó: ${stats.sourceErrors}", stats.sourceEnded != null)
    }

    /** El celular rearma su red: la conexión se anota como corte del celular y CastManager se entera para retomar. */
    @Test
    fun phoneNetworkDropIsReportedAndAnnounced() {
        val drops = java.util.concurrent.atomic.AtomicInteger()
        val previousCheck = MediaStreamServer.isPhoneNetworkDrop
        MediaStreamServer.isPhoneNetworkDrop = { true } // en Android: ECONNABORTED al rearmar la red
        MediaStreamServer.onPhoneNetworkDrop = { drops.incrementAndGet() }
        try {
            cdn.override = { p -> if (p.endsWith(".ts")) Thread.sleep(300); null }
            session = MediaStreamServer.prepareHls(cdn.baseUrl + "ts/index.m3u8", emptyMap())
            path = URL(MediaStreamServer.urlFor(session)).file
            openAndRead(200_000).close()
            val end = ended(session.stats, 1).end.orEmpty()
            assertTrue(end, end.startsWith(MediaStreamServer.PHONE_NETWORK_DROP))
            assertEquals(1, drops.get())

            // Un Stop de Castly no es un corte de red
            openAndRead(200_000).use { MediaStreamServer.cancelActiveStreams() }
            assertTrue(ended(session.stats, 2).end.orEmpty().startsWith("la cortó Castly"))
            assertEquals(1, drops.get())
        } finally {
            MediaStreamServer.isPhoneNetworkDrop = previousCheck
            MediaStreamServer.onPhoneNetworkDrop = null
        }
    }

        /** Conecta como el TV y lee [bytes] de video. */
    private fun openAndRead(bytes: Int): Socket {
        val s = Socket()
        s.connect(InetSocketAddress("127.0.0.1", port), 5_000)
        s.soTimeout = 30_000
        s.getOutputStream().apply { write("GET $path HTTP/1.1${CRLF}Host: tv$CRLF$CRLF".toByteArray()); flush() }
        val input = s.getInputStream()
        while (readLine(input).isNotEmpty()) Unit
        var read = 0
        val buffer = ByteArray(16 * 1024)
        while (read < bytes) {
            val n = input.read(buffer)
            check(n > 0) { "el stream terminó a los $read bytes" }
            read += n
        }
        return s
    }

    /** La conexión número [number] del TV, cuando ya terminó. */
    private fun ended(stats: StreamStats, number: Int): StreamStats.Connection {
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            stats.connections.firstOrNull { it.number == number && it.end != null }?.let { return it }
            Thread.sleep(50)
        }
        error("la conexión $number no terminó: ${stats.connections.map { it.end }}")
    }

    @Test
    fun headHasNoBody() {
        val head = request("HEAD")
        assertEquals(200, head.status)
        assertEquals("video/mpeg", head.headers["content-type"])
        assertEquals(0, head.body.size)
    }

    @Test
    fun rangeParsing() {
        assertEquals(1234L, MediaStreamServer.rangeStart("bytes=1234-"))
        assertEquals(1234L, MediaStreamServer.rangeStart("bytes=1234-5678"))
        assertEquals(0L, MediaStreamServer.rangeStart("bytes=0-"))
        assertEquals(0L, MediaStreamServer.rangeStart(null))
        assertEquals(0L, MediaStreamServer.rangeStart("bytes=-500")) // sufijo: no aplica a un stream sin fin
        assertEquals(0L, MediaStreamServer.rangeStart("basura"))
    }

    @Test
    fun staleVodRangeReturns200AndSafeContentRangeNeverOverflows() {
        assertEquals("bytes ${Long.MAX_VALUE - 5}-${Long.MAX_VALUE}/*", MediaStreamServer.safeContentRange(Long.MAX_VALUE - 5))
        val index = HlsStreamer.ResumeIndex().apply { record(0L, 0L, 1880) }
        assertEquals(0L to 500L, index.locate(500L))
        assertEquals(1L to 0L, index.locate(1880L + 1024L))
        assertEquals(null, index.locate(1880L + 200_000L))

        val hugeRange = request("GET", "bytes=99999999-")
        assertEquals(200, hugeRange.status)
    }

    @Test
    fun segmentCacheKeySeparatesRecycledLiveSequencesAndClearEmptiesCache() {
        val streamer = HlsStreamer(UpstreamClient())
        val seg0 = com.personal.castly.core.stream.HlsSegment("https://cdn/chunk_0.ts", 4.0, 0L, null, null, false)
        val seg6 = com.personal.castly.core.stream.HlsSegment("https://cdn/chunk_0.ts", 4.0, 6L, null, null, false)
        assertTrue(streamer.cacheKey(seg0) != streamer.cacheKey(seg6))

        val cache = HlsStreamer.SegmentCache(capacity = 4)
        var loads = 0
        val bytes = byteArrayOf(0x47, 1, 2)
        assertArrayEquals(bytes, cache.load(streamer.cacheKey(seg0)) { loads++; bytes })
        assertArrayEquals(bytes, cache.load(streamer.cacheKey(seg0)) { loads++; bytes })
        assertEquals(1, loads)
        cache.clear()
        assertArrayEquals(bytes, cache.load(streamer.cacheKey(seg0)) { loads++; bytes })
        assertEquals(2, loads)
    }

    @Test
    fun sessionIdOfAcceptsAbsoluteFormHttpTargets() {
        assertEquals("abc123", MediaStreamServer.sessionIdOf("http://192.168.1.20:46000/abc123/stream.ts"))
        assertEquals("abc123", MediaStreamServer.sessionIdOf("http://192.168.1.20:46000/abc123/stream.ts?x=1"))
        assertEquals("abc123", MediaStreamServer.sessionIdOf("/abc123/stream.ts"))
    }

    @Test
    fun stopMarksActiveStreamAsClosedByApp() {
        cdn.override = { p -> if (p.endsWith(".ts")) Thread.sleep(300); null }
        session = MediaStreamServer.prepareHls(cdn.baseUrl + "ts/index.m3u8", emptyMap())
        path = URL(MediaStreamServer.urlFor(session)).file
        openAndRead(32_000).use {
            MediaStreamServer.stop()
            val end = ended(session.stats, 1).end.orEmpty()
            assertEquals("la cortó Castly (stop, salto u otro video)", end)
        }
    }

    @Test
    fun prepareLocalFileSupportsHeadFullGetRanges416AndShiftedSubtitles() {
        val data = ByteArray(100) { i -> (i and 0xFF).toByte() }
        val localSource = object : LocalMediaSource {
            override val sizeBytes: Long = data.size.toLong()
            override val mimeType: String = "video/x-matroska"
            override val displayName: String = "pelicula.mkv"
            override fun open(offsetBytes: Long): InputStream =
                ByteArrayInputStream(data, offsetBytes.toInt(), data.size - offsetBytes.toInt())
        }
        val baseSession = MediaStreamServer.prepareLocalFile("content://media/external/video/9", localSource)
        val track = Subtitles.Track(
            cues = listOf(Subtitles.Cue(2_000L, 4_000L, "Hola local")),
            source = "content://subs/es.srt",
            language = "es",
            shiftMs = 500L
        )
        session = MediaStreamServer.withSubtitles(baseSession, track)
        val url = MediaStreamServer.urlFor(session)
        assertTrue(url, url.endsWith("/video.mkv"))
        path = URL(url).file

        val head = request("HEAD")
        assertEquals(200, head.status)
        assertEquals("video/x-matroska", head.headers["content-type"])
        assertEquals("100", head.headers["content-length"])
        assertEquals("bytes", head.headers["accept-ranges"])
        assertTrue(head.headers["captioninfo.sec"].orEmpty().endsWith("/sub.srt"))
        assertEquals(0, head.body.size)

        val full = request("GET")
        assertEquals(200, full.status)
        assertArrayEquals(data, full.body)

        val mid = request("GET", "bytes=10-29")
        assertEquals(206, mid.status)
        assertEquals("bytes 10-29/100", mid.headers["content-range"])
        assertEquals("20", mid.headers["content-length"])
        assertArrayEquals(data.copyOfRange(10, 30), mid.body)

        val tail = request("GET", "bytes=50-")
        assertEquals(206, tail.status)
        assertEquals("bytes 50-99/100", tail.headers["content-range"])
        assertArrayEquals(data.copyOfRange(50, 100), tail.body)

        val suffix = request("GET", "bytes=-10")
        assertEquals(206, suffix.status)
        assertEquals("bytes 90-99/100", suffix.headers["content-range"])
        assertArrayEquals(data.copyOfRange(90, 100), suffix.body)

        val badRange = request("GET", "bytes=200-")
        assertEquals(416, badRange.status)
        assertEquals("bytes */100", badRange.headers["content-range"])

        path = URL(MediaStreamServer.subtitlesUrlFor(session)!!).file
        val sub = request("GET")
        assertEquals(200, sub.status)
        assertTrue(String(sub.body, Charsets.UTF_8).contains("00:00:02,500 --> 00:00:04,500"))
    }

    private companion object {
        val CRLF = String(charArrayOf(13.toChar(), 10.toChar()))
    }
}
