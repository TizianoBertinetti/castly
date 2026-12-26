package com.personal.castly.core.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Qué pistas de audio y subtítulos se ofrecen y cuál se elige sola. */
class TrackSelectionTest {

    private val base = "https://cdn/m.m3u8"

    private fun master(vararg lines: String) = (listOf("#EXTM3U") + lines).joinToString("\n")

    private val twoSpanish = master(
        """#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="Castellano",LANGUAGE="es",URI="cas.m3u8"""",
        """#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="Latino",LANGUAGE="es",URI="lat.m3u8"""",
        """#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="English",LANGUAGE="en",DEFAULT=YES,URI="en.m3u8"""",
        """#EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=1280x720,AUDIO="a"""",
        "v.m3u8"
    )

    private fun audio(text: String, key: String?) = HlsPlaylist.parseMaster(text, base, key).single().audioUrl

    @Test
    fun `latino y castellano con el mismo idioma se pueden elegir por separado`() {
        val audios = HlsPlaylist.options(twoSpanish, base).audios
        assertEquals(listOf("Castellano", "Latino", "English"), audios.map { it.label })
        assertEquals(3, audios.map { it.key }.toSet().size)
        assertEquals("https://cdn/lat.m3u8", audio(twoSpanish, null))
        assertEquals("https://cdn/cas.m3u8", audio(twoSpanish, audios[0].key))
        assertEquals("https://cdn/lat.m3u8", audio(twoSpanish, audios[1].key))
    }

    @Test
    fun `una eleccion guardada de otro video cae en el mismo idioma`() {
        val other = twoSpanish.replace("Castellano", "Español 1").replace("Latino", "Español 2")
        assertTrue(audio(other, "es|castellano")!!.let { "cas" in it || "lat" in it })
        assertEquals("https://cdn/en.m3u8", audio(twoSpanish, "en"))
        assertEquals("https://cdn/lat.m3u8", audio(twoSpanish, "ja"))
    }

    @Test
    fun `la audiodescripcion no se elige sola aunque este en español`() {
        val text = master(
            """#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="Español",LANGUAGE="es",CHARACTERISTICS="public.accessibility.describes-video",URI="ad.m3u8"""",
            """#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="Español ",LANGUAGE="es",URI="es.m3u8"""",
            """#EXT-X-STREAM-INF:BANDWIDTH=1,AUDIO="a"""",
            "v.m3u8"
        )
        assertEquals("https://cdn/es.m3u8", audio(text, null))
        assertEquals("https://cdn/es.m3u8", audio(text, "es"))
        assertTrue(HlsPlaylist.options(text, base).audios.any { "audiodescripción" in it.label })
    }

    @Test
    fun `los nombres del empaquetador se cambian por el idioma y los canales`() {
        val text = master(
            """#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="stream_5",LANGUAGE="en",CHANNELS="2",URI="en2.m3u8"""",
            """#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="stream_6",LANGUAGE="en",CHANNELS="6",URI="en6.m3u8"""",
            """#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="stream_9",LANGUAGE="es",CHANNELS="2",URI="es.m3u8"""",
            """#EXT-X-STREAM-INF:BANDWIDTH=1,AUDIO="a"""",
            "v.m3u8"
        )
        assertEquals(listOf("Inglés", "Inglés (5.1)", "Español"), HlsPlaylist.options(text, base).audios.map { it.label })
    }

    @Test
    fun `con el mismo video en AAC y en Dolby va el AAC`() {
        val text = master(
            """#EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1920x1080,CODECS="avc1.640028,mp4a.40.2"""", "aac-lo.m3u8",
            """#EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.640028,mp4a.40.2"""", "aac.m3u8",
            """#EXT-X-STREAM-INF:BANDWIDTH=6500000,RESOLUTION=1920x1080,CODECS="avc1.640028,ec-3"""", "dolby.m3u8"
        )
        assertEquals("https://cdn/aac.m3u8", HlsPlaylist.pickVariant(HlsPlaylist.parseMaster(text, base))!!.url)
        val onlyDolby = text.lines().let { it.take(1) + it.takeLast(2) }.joinToString("\n")
        assertEquals("https://cdn/dolby.m3u8", HlsPlaylist.pickVariant(HlsPlaylist.parseMaster(onlyDolby, base))!!.url)
    }

    @Test
    fun `los subtitulos forzados se ofrecen pero no se mandan solos`() {
        val text = master(
            """#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="s",NAME="Español",LANGUAGE="es",FORCED=YES,URI="forzados.m3u8"""",
            """#EXT-X-STREAM-INF:BANDWIDTH=1,SUBTITLES="s"""", "v.m3u8"
        )
        val options = HlsPlaylist.options(text, base)
        assertFalse(options.hasSpanishSubtitles)
        assertEquals("Español (forzados)", options.subtitles.single().label)
    }

    private val mpd = """<?xml version="1.0"?><MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT8S"><Period>
        <AdaptationSet contentType="video" mimeType="video/mp4"><Representation id="v" bandwidth="1000" height="720" codecs="avc1.64001f"><BaseURL>v.mp4</BaseURL></Representation></AdaptationSet>
        <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="es"><Role schemeIdUri="urn:mpeg:dash:role:2011" value="description"/><Representation id="ad" bandwidth="200000" codecs="mp4a.40.2"><BaseURL>ad.mp4</BaseURL></Representation></AdaptationSet>
        <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="es"><Representation id="es" bandwidth="96000" codecs="mp4a.40.2"><BaseURL>es.mp4</BaseURL></Representation><Representation id="es-ec3" bandwidth="384000" codecs="ec-3"><BaseURL>ec3.mp4</BaseURL></Representation></AdaptationSet>
        <AdaptationSet contentType="text" mimeType="application/mp4" lang="es"><Representation id="sub 1" bandwidth="1" codecs="stpp"><SegmentTemplate timescale="1" duration="4" startNumber="1" initialization="i.mp4" media="s_${'$'}Number${'$'}.m4s"/></Representation></AdaptationSet>
        </Period></MPD>"""

    @Test
    fun `en DASH tampoco gana la audiodescripcion ni el Dolby`() {
        val options = DashManifest.options(mpd, "https://cdn/a/m.mpd")
        assertEquals(listOf("Español (audiodescripción)", "Español"), options.audios.map { it.label })
        val plain = options.audios[1].key
        assertEquals("es", plain)
        val parsed = DashManifest.parse(mpd.replace("<BaseURL>es.mp4</BaseURL>", TEMPLATE).replace("<BaseURL>v.mp4</BaseURL>", TEMPLATE).replace("<BaseURL>ad.mp4</BaseURL>", TEMPLATE), "https://cdn/a/m.mpd")
        val picked = DashManifest.selectAndBuild(parsed) { _, _ -> ByteArray(0) }
        assertTrue(picked.audioPlaylist!!.segments.first().url, picked.audioPlaylist!!.segments.first().url.endsWith("/es_1.m4s"))
    }

    @Test
    fun `los subtitulos en pedazos de un DASH se ofrecen y se pueden ubicar de nuevo`() {
        val sub = DashManifest.options(mpd, "https://cdn/a/m.mpd?t=1").subtitles.single()
        assertEquals("Español", sub.label)
        val (manifest, id) = DashManifest.subtitleTrackOf(sub.url)!!
        assertEquals("https://cdn/a/m.mpd?t=1", manifest)
        assertEquals("sub 1", id)
        val (playlist, shift) = DashManifest.subtitlePlaylists(DashManifest.parse(mpd, manifest), id) { _, _ -> ByteArray(0) }.single()
        assertEquals(listOf("https://cdn/a/s_1.m4s", "https://cdn/a/s_2.m4s"), playlist.segments.map { it.url })
        assertEquals(0L, shift)
        assertNull(DashManifest.subtitleTrackOf("https://cdn/es.vtt"))
    }

    @Test
    fun `una ruta con caracteres raros no rompe el playlist`() {
        val playlist = HlsPlaylist.parseMedia("#EXTM3U\n#EXTINF:4,\nseg|1[a].ts\n#EXT-X-ENDLIST", "https://cdn/x/a.m3u8")
        assertTrue(playlist.segments.single().url.startsWith("https://cdn/x/seg"))
    }

    private companion object {
        const val TEMPLATE = "<SegmentTemplate timescale=\"1\" duration=\"4\" startNumber=\"1\" initialization=\"\$RepresentationID\$_i.mp4\" media=\"\$RepresentationID\$_\$Number\$.m4s\"/>"
    }

    @Test
    fun `si ninguna calidad entra va la mas chica, y el Dolby solo si no hay otra`() {
        fun pick(max: Int, vararg v: String) = HlsPlaylist.pickVariant(
            HlsPlaylist.parseMaster(master(*v.flatMap { listOf("#EXT-X-STREAM-INF:$it", it.substringAfter("RESOLUTION=").take(9).lowercase() + v.indexOf(it)) }.toTypedArray()), base), max
        )!!.let { it.height to it.bandwidth }
        val fhd = """BANDWIDTH=900,CODECS="avc1.6,ec-3",RESOLUTION=1920x1080"""
        val fhdAac = """BANDWIDTH=800,CODECS="avc1.6,mp4a.40.2",RESOLUTION=1920x1080"""
        val hd = """BANDWIDTH=300,CODECS="avc1.6,mp4a.40.2",RESOLUTION=1280x720"""
        assertEquals(720 to 300L, pick(480, fhd, hd))
        assertEquals(1080 to 800L, pick(1080, fhd, fhdAac, hd))
        assertEquals("no baja de calidad por el Dolby", 1080 to 900L, pick(1080, fhd, hd))
    }
}
