package com.personal.castly.core.stream

import com.personal.castly.core.stream.convert.CueFinder
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class LiveSubtitlesTest {

    private val server = MockWebServer()
    @Volatile private var first = 10L
    @Volatile private var ended = false
    private val asked = java.util.concurrent.CopyOnWriteArrayList<String>()

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!.trimStart('/')
                asked += path
                if (path == "subs.m3u8") return MockResponse().setBody(
                    "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:$first\n" +
                        (first until first + 3).joinToString("") { "#EXTINF:4,\n$it.vtt\n" } + if (ended) "#EXT-X-ENDLIST\n" else ""
                )
                if (path == "11.vtt") return MockResponse().setResponseCode(500)
                val n = path.substringBefore('.').toLong()
                // El reloj del video va por n*4 segundos y cada pedazo cuenta desde cero
                return MockResponse().setBody("WEBVTT\nX-TIMESTAMP-MAP=LOCAL:00:00:00.000,MPEGTS:${n * 4 * 90_000}\n\n00:00.500 --> 00:02.000\nlinea $n\n")
            }
        }
        server.start()
    }

    @After fun stop() = server.shutdown()

    @Test
    fun `va sumando lo nuevo con el reloj del video`() {
        val live = LiveSubtitles(server.url("/subs.m3u8").toString(), emptyMap(), UpstreamClient(), pollMs = { 50L })
        assertEquals(50L, live.poll())
        first = 12
        live.poll()
        assertEquals("cada pedazo se baja una sola vez", asked.size, asked.filter { it.endsWith(".vtt") }.distinct().size + 2)
        ended = true
        assertNull("terminó la transmisión", live.poll())

        val finder = CueFinder { Subtitles.Track(emptyList(), "vivo", "es", live = live) }
        assertEquals("linea 10", finder.at(41_000))
        assertNull("el que falló se saltea", finder.at(45_000))
        assertEquals("linea 14", finder.at(57_000))
    }

    @Test
    fun `aguanta que el reloj del video de la vuelta`() {
        val wrap = (1L shl 33) / 90
        val source = object : Subtitles.LiveSource {
            override fun current() = listOf(Subtitles.Cue(wrap - 1_000, wrap + 2_000, "vuelta"))
        }
        val finder = CueFinder { Subtitles.Track(emptyList(), "vivo", "es", live = source) }
        assertEquals("vuelta", finder.at(wrap - 500))
        assertEquals("vuelta", finder.at(500))
    }
}
