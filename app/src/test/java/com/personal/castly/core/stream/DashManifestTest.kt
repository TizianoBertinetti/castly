package com.personal.castly.core.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

class DashManifestTest {

    @Test
    fun `looksLikeDash detecta encabezados MPD con BOM xml decl y comentarios pero rechaza HTML y HLS`() {
        assertTrue(DashManifest.looksLikeDash("""<MPD type="static"><Period/></MPD>"""))
        assertTrue(DashManifest.looksLikeDash("\uFEFF  <?xml version=\"1.0\"?>\n<!-- demo -->\n<mpd xmlns=\"urn:mpeg:dash:schema:mpd:2011\">"))
        assertFalse(DashManifest.looksLikeDash("#EXTM3U\n#EXT-X-VERSION:3"))
        assertFalse(DashManifest.looksLikeDash("<html><body><p>MPD</p></body></html>"))
        assertFalse(DashManifest.looksLikeDash("<mpdinfo/>"))
    }

    @Test
    fun `parseIsoDuration y expandTemplate procesan formatos estandar`() {
        assertEquals(3723.5, DashManifest.parseIsoDuration("PT1H2M3.5S")!!, 1e-6)
        assertEquals(86_400.0 + 43_200.0, DashManifest.parseIsoDuration("P1DT12H")!!, 1e-6)
        assertEquals(0.0, DashManifest.parseIsoDuration("PT0S")!!, 1e-6)
        assertNull(DashManifest.parseIsoDuration("PT"))
        assertNull(DashManifest.parseIsoDuration("invalido"))

        assertEquals(
            "price\$-720p/seg-00042-t090000-bw2500000.m4s",
            DashManifest.expandTemplate(
                "price\$\$-\$RepresentationID\$/seg-\$Number%05d\$-t\$Time%06d\$-bw\$Bandwidth\$.m4s",
                repId = "720p",
                bandwidth = 2_500_000L,
                number = 42L,
                time = 90_000L
            )
        )
        assertEquals(
            "usd\$100/v720/00005.m4s",
            DashManifest.expandTemplate(
                "usd\$\$100/\$RepresentationID\$/\$Number%05d\$.m4s",
                repId = "v720",
                bandwidth = 1_000_000L,
                number = 5L,
                time = 0L
            )
        )
    }

    @Test
    fun `parse y selectAndBuild con SegmentTemplate timeline multi audio multi calidad y subtitulos`() {
        val mpd = """
            <?xml version="1.0" encoding="utf-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT12S">
              <BaseURL>https://cdn.example.com/vod/</BaseURL>
              <Period id="p1" duration="PT12S">
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <SegmentTemplate timescale="1000" initialization="${'$'}RepresentationID${'$'}/init.mp4" media="${'$'}RepresentationID${'$'}/seg-${'$'}Number%03d${'$'}.m4s" startNumber="1">
                    <SegmentTimeline>
                      <S t="0" d="4000" r="2"/>
                    </SegmentTimeline>
                  </SegmentTemplate>
                  <Representation id="v2160-av1" bandwidth="8000000" width="3840" height="2160" codecs="av01.0.08M.08"/>
                  <Representation id="v1080-hevc" bandwidth="4000000" width="1920" height="1080" codecs="hev1.1.6.L120.90"/>
                  <Representation id="v1080" bandwidth="3000000" width="1920" height="1080" codecs="avc1.640028"/>
                  <Representation id="v720" bandwidth="1500000" width="1280" height="720" codecs="avc1.4d401f"/>
                  <Representation id="v480" bandwidth="700000" width="854" height="480" codecs="avc1.42c01e"/>
                </AdaptationSet>
                <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="en" codecs="mp4a.40.2">
                  <Label>Inglés</Label>
                  <Role schemeIdUri="urn:mpeg:dash:role:2011" value="main"/>
                  <SegmentTemplate timescale="1000" initialization="audio/${'$'}RepresentationID${'$'}/init.mp4" media="audio/${'$'}RepresentationID${'$'}/${'$'}Number${'$'}.m4s" startNumber="1">
                    <SegmentTimeline><S t="0" d="4000" r="2"/></SegmentTimeline>
                  </SegmentTemplate>
                  <Representation id="en-128" bandwidth="128000"/>
                </AdaptationSet>
                <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="es-419" codecs="mp4a.40.2">
                  <Label>Español Latino</Label>
                  <SegmentTemplate timescale="1000" initialization="audio/${'$'}RepresentationID${'$'}/init.mp4" media="audio/${'$'}RepresentationID${'$'}/${'$'}Number${'$'}.m4s" startNumber="1">
                    <SegmentTimeline><S t="0" d="4000" r="2"/></SegmentTimeline>
                  </SegmentTemplate>
                  <Representation id="es-128" bandwidth="128000"/>
                </AdaptationSet>
                <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="es" codecs="opus">
                  <Label>Opus Español</Label>
                  <Representation id="opus-128" bandwidth="128000"/>
                </AdaptationSet>
                <AdaptationSet contentType="text" mimeType="text/vtt" lang="es-AR">
                  <Label>Subtítulos AR</Label>
                  <Representation id="sub-es" bandwidth="1000">
                    <BaseURL>subs/es-ar.vtt</BaseURL>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()

        val opts = DashManifest.options(mpd, "https://origin.example.com/dash/master.mpd")
        assertEquals(listOf(1080, 720, 480), opts.heights)
        assertEquals(listOf("en" to "Inglés", "es-419" to "Español Latino"), opts.audios.map { it.key to it.label })
        assertTrue(opts.hasSpanishSubtitles)
        assertEquals(
            listOf(SubtitleOption("https://cdn.example.com/vod/subs/es-ar.vtt", "Subtítulos AR", "https://cdn.example.com/vod/subs/es-ar.vtt", "es-AR")),
            opts.subtitles
        )

        val parsed = DashManifest.parse(mpd, "https://origin.example.com/dash/master.mpd")
        // Por defecto: H.264 1080p y audio latino + subtítulo vtt
        val defSelected = DashManifest.selectAndBuild(parsed, StreamChoice()) { _, _ -> ByteArray(0) }
        assertEquals(1080, defSelected.variant.height)
        assertEquals("avc1.640028", defSelected.variant.codecs)
        assertTrue(defSelected.audioSpanish)
        assertEquals(3, defSelected.videoPlaylist.segments.size)
        assertEquals("https://cdn.example.com/vod/v1080/init.mp4", defSelected.videoPlaylist.initSegmentUrl)
        assertEquals("https://cdn.example.com/vod/v1080/seg-001.m4s", defSelected.videoPlaylist.segments[0].url)
        assertEquals("https://cdn.example.com/vod/v1080/seg-003.m4s", defSelected.videoPlaylist.segments[2].url)
        assertEquals(4.0, defSelected.videoPlaylist.segments[0].durationSec, 1e-6)
        assertEquals("https://cdn.example.com/vod/audio/es-128/1.m4s", defSelected.audioPlaylist?.segments?.get(0)?.url)
        assertEquals("https://cdn.example.com/vod/subs/es-ar.vtt", defSelected.subtitles.single().url)

        // Elección manual: max 720p y audio "en"
        val customSelected = DashManifest.selectAndBuild(parsed, StreamChoice(maxHeight = 720, audioKey = "en")) { _, _ -> ByteArray(0) }
        assertEquals(720, customSelected.variant.height)
        assertFalse(customSelected.audioSpanish)
        assertEquals("https://cdn.example.com/vod/audio/en-128/2.m4s", customSelected.audioPlaylist?.segments?.get(1)?.url)
    }

    @Test
    fun `SegmentTemplate fijo soporta VOD y ventana dynamic en vivo`() {
        val vodMpd = """
            <MPD type="static" mediaPresentationDuration="PT10S">
              <Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <SegmentTemplate timescale="1000" duration="4000" startNumber="1" initialization="init.m4s" media="chunk-${'$'}Number${'$'}.m4s"/>
                  <Representation id="v720" bandwidth="1500000" height="720" codecs="avc1.4d401f"/>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val vod = DashManifest.selectAndBuild(
            DashManifest.parse(vodMpd, "https://cdn.example.com/live/dash.mpd"),
            StreamChoice()
        ) { _, _ -> ByteArray(0) }
        assertFalse(vod.videoPlaylist.isLive)
        assertEquals(3, vod.videoPlaylist.segments.size)
        assertEquals(4.0, vod.videoPlaylist.segments[0].durationSec, 1e-6)
        assertEquals(2.0, vod.videoPlaylist.segments[2].durationSec, 1e-6)

        val liveMpd = """
            <MPD type="dynamic" availabilityStartTime="2026-11-24T00:00:00Z">
              <Period start="PT0S">
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <SegmentTemplate timescale="1" duration="5" startNumber="100" media="seg-${'$'}Number${'$'}.m4s"/>
                  <Representation id="live" bandwidth="2000000" height="720" codecs="avc1.4d401f"/>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val liveParsed = DashManifest.parse(liveMpd, "https://live.example.com/manifest.mpd")
        val t0Epoch = DashManifest.parseIsoInstantEpochSec("2026-11-24T00:00:00Z")!!
        // 500 s después de availabilityStartTime con segmentos de 5 s -> borde en #100 + 100 - 1 = #199
        val live = DashManifest.selectAndBuild(liveParsed, nowEpochSec = t0Epoch + 500.0) { _, _ -> ByteArray(0) }
        assertTrue(live.videoPlaylist.isLive)
        assertEquals(199L, live.videoPlaylist.segments.last().sequence)
        assertEquals("https://live.example.com/seg-199.m4s", live.videoPlaylist.segments.last().url)
    }

    @Test
    fun `SegmentList SegmentBase con sidx y multi periodo VOD generan discontinuidades e initMaps`() {
        val listMpd = """
            <MPD type="static" mediaPresentationDuration="PT12S">
              <BaseURL>https://cdn.example.com/</BaseURL>
              <Period id="ad" duration="PT4S">
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation id="ad-v" bandwidth="1000000" height="720" codecs="avc1.4d401f">
                    <BaseURL>ad/</BaseURL>
                    <SegmentList timescale="1" duration="4">
                      <Initialization sourceURL="init.mp4" range="0-499"/>
                      <SegmentURL media="part1.m4s" mediaRange="500-999"/>
                    </SegmentList>
                  </Representation>
                </AdaptationSet>
              </Period>
              <Period id="main" start="PT4S" duration="PT8S">
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation id="main-v" bandwidth="2000000" height="1080" codecs="avc1.640028">
                    <BaseURL>main/</BaseURL>
                    <SegmentTemplate timescale="1000" initialization="init_main.mp4" media="chunk-${'$'}Number${'$'}.m4s" startNumber="1">
                      <SegmentTimeline><S t="0" d="4000" r="1"/></SegmentTimeline>
                    </SegmentTemplate>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val multi = DashManifest.selectAndBuild(
            DashManifest.parse(listMpd, "https://cdn.example.com/vod.mpd"),
            StreamChoice()
        ) { _, _ -> ByteArray(0) }
        assertEquals(3, multi.videoPlaylist.segments.size)
        assertEquals(listOf(0L, 1L, 2L), multi.videoPlaylist.segments.map { it.sequence })
        assertFalse(multi.videoPlaylist.segments[0].discontinuity)
        assertTrue(multi.videoPlaylist.segments[1].discontinuity)
        assertFalse(multi.videoPlaylist.segments[2].discontinuity)
        assertEquals("https://cdn.example.com/ad/init.mp4", multi.videoPlaylist.segments[0].initMap?.url)
        assertEquals(0L..499L, multi.videoPlaylist.segments[0].initMap?.byteRange)
        assertEquals("https://cdn.example.com/main/init_main.mp4", multi.videoPlaylist.segments[1].initMap?.url)

        // SegmentBase + sidx
        val sidxBytes = buildSimpleSidx(firstOffset = 0L, refs = listOf(1_000 to 90_000, 1_500 to 180_000))
        val initSize = 400L
        val indexRangeStart = initSize
        val indexRangeEnd = initSize + sidxBytes.size - 1L
        val sidxMpd = """
            <MPD type="static" mediaPresentationDuration="PT3S">
              <Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation id="yt" bandwidth="2000000" height="1080" codecs="avc1.640028">
                    <BaseURL>https://cdn.example.com/video.mp4</BaseURL>
                    <SegmentBase indexRange="$indexRangeStart-$indexRangeEnd">
                      <Initialization range="0-${initSize - 1}"/>
                    </SegmentBase>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        var fetchedRange: LongRange? = null
        val sbSelected = DashManifest.selectAndBuild(DashManifest.parse(sidxMpd, "https://cdn.example.com/p.mpd")) { _, range ->
            fetchedRange = range
            sidxBytes
        }
        assertEquals(indexRangeStart..indexRangeEnd, fetchedRange)
        assertEquals(2, sbSelected.videoPlaylist.segments.size)
        val anchor = indexRangeStart + sidxBytes.size
        assertEquals(anchor..(anchor + 999L), sbSelected.videoPlaylist.segments[0].byteRange)
        assertEquals((anchor + 1_000L)..(anchor + 2_499L), sbSelected.videoPlaylist.segments[1].byteRange)
        assertEquals(0L..399L, sbSelected.videoPlaylist.initByteRange)

        // Sin decir dónde están el índice ni la cabecera: todo lo que hay antes del primer segmento es cabecera
        val bareMpd = sidxMpd.replace(Regex("<SegmentBase.*</SegmentBase>", RegexOption.DOT_MATCHES_ALL), "<SegmentBase/>")
        val bare = DashManifest.selectAndBuild(DashManifest.parse(bareMpd, "https://cdn.example.com/p.mpd")) { _, _ -> sidxBytes }
        assertEquals(0L until sidxBytes.size.toLong(), bare.videoPlaylist.initByteRange)
    }

    @Test
    fun `XXE bloqueado DRM rechazado y pista clara coexiste con DRM`() {
        val xxeMpd = """
            <!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
            <MPD type="static"><Period><AdaptationSet contentType="video"><Representation id="1" bandwidth="100"/></AdaptationSet></Period></MPD>
        """.trimIndent()
        var xxeRejected = false
        try {
            DashManifest.parse(xxeMpd, "https://cdn.example.com/xxe.mpd")
        } catch (_: IOException) {
            xxeRejected = true
        }
        assertTrue(xxeRejected)

        val drmOnlyMpd = """
            <MPD type="static">
              <Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"/>
                  <SegmentTemplate timescale="1" duration="4" media="${'$'}Number${'$'}.m4s"/>
                  <Representation id="enc" bandwidth="1000000" height="720" codecs="avc1.4d401f"/>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val drmError = runCatching {
            DashManifest.selectAndBuild(DashManifest.parse(drmOnlyMpd, "https://cdn.example.com/drm.mpd")) { _, _ -> ByteArray(0) }
        }.exceptionOrNull()
        assertNotNull(drmError)
        assertTrue(drmError!!.message.orEmpty().contains("DRM"))

        val mixedDrmMpd = """
            <MPD type="static" mediaPresentationDuration="PT4S">
              <Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <SegmentTemplate timescale="1" duration="4" initialization="init.mp4" media="${'$'}RepresentationID${'$'}/${'$'}Number${'$'}.m4s"/>
                  <Representation id="hd-drm" bandwidth="4000000" height="1080" codecs="avc1.640028">
                    <ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"/>
                  </Representation>
                  <Representation id="sd-clear" bandwidth="1000000" height="480" codecs="avc1.42c01e">
                    <ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="clear"/>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val clearPick = DashManifest.selectAndBuild(DashManifest.parse(mixedDrmMpd, "https://cdn.example.com/mix.mpd")) { _, _ -> ByteArray(0) }
        assertEquals(480, clearPick.variant.height)
    }

    private fun buildSimpleSidx(firstOffset: Long, refs: List<Pair<Int, Int>>): ByteArray {
        val body = ByteArrayOutputStream().apply {
            write(intBe(0)) // version 0 + flags
            write(intBe(1)) // reference_ID
            write(intBe(90_000)) // timescale
            write(intBe(0)) // earliest_presentation_time
            write(intBe(firstOffset.toInt()))
            write(byteArrayOf(0, 0, (refs.size shr 8).toByte(), (refs.size and 0xFF).toByte()))
            for ((sz, dur) in refs) {
                write(intBe(sz))
                write(intBe(dur))
                write(intBe(0))
            }
        }.toByteArray()
        val total = 8 + body.size
        return intBe(total) + "sidx".toByteArray(Charsets.ISO_8859_1) + body
    }

    private fun intBe(v: Int): ByteArray = byteArrayOf(
        ((v ushr 24) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        (v and 0xFF).toByte()
    )

    @Test
    fun `avisos sin DRM con la pelicula protegida no se mandan`() {
        val mpd = """
            <MPD type="static" mediaPresentationDuration="PT64S">
              <Period duration="PT4S">
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <SegmentTemplate timescale="1" duration="4" media="ad${'$'}Number${'$'}.m4s"/>
                  <Representation id="ad" bandwidth="1000000" height="720" codecs="avc1.4d401f"/>
                </AdaptationSet>
              </Period>
              <Period duration="PT60S">
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"/>
                  <SegmentTemplate timescale="1" duration="4" media="m${'$'}Number${'$'}.m4s"/>
                  <Representation id="main" bandwidth="2000000" height="720" codecs="avc1.4d401f"/>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val error = runCatching {
            DashManifest.selectAndBuild(DashManifest.parse(mpd, "https://cdn.example.com/a.mpd")) { _, _ -> ByteArray(0) }
        }.exceptionOrNull()
        assertTrue(error?.message.orEmpty(), "DRM" in error?.message.orEmpty())
    }

    @Test
    fun `resolveUrl acepta nombres con barra vertical o corchetes`() {
        for (name in listOf("video|720.m4s", "video[hd].m4s")) {
            val url = DashManifest.resolveUrl("https://cdn.example.com/a/m.mpd", name)
            assertTrue(url, url.startsWith("https://cdn.example.com/a/video"))
        }
    }

    /** Un manifiesto de un solo video; [template] es lo que describe sus pedazos, con # en lugar de `$`. */
    private fun oneVideo(template: String, mpd: String = """type="static" mediaPresentationDuration="PT20S"""") = DashManifest.parse(
        """<MPD $mpd><Period><AdaptationSet contentType="video">$template
           <Representation id="v" bandwidth="9" height="720" codecs="avc1.4d401f"/></AdaptationSet></Period></MPD>""".replace('#', '$'),
        "https://cdn.example.com/x/m.mpd"
    )

    private fun segmentsOf(parsed: DashManifest.ParsedDash, now: Double = 0.0) =
        DashManifest.selectAndBuild(parsed, nowEpochSec = now) { _, _ -> ByteArray(0) }.videoPlaylist

    @Test
    fun `la linea de tiempo respeta saltos y repeticiones abiertas`() {
        val list = segmentsOf(
            oneVideo(
                """<SegmentTemplate timescale="10" startNumber="5" presentationTimeOffset="100" media="#Number#-#Time#.m4s"><SegmentTimeline>
                   <S t="100" d="20" r="1"/><S t="160" d="0"/><S t="160" d="30" r="-1"/><S t="220" d="40" r="-1"/>
                   </SegmentTimeline></SegmentTemplate>"""
            )
        )
        // 100 y 120; salto a 160 y se repite hasta 220; desde ahí hasta el final del período (20 s = 300)
        assertEquals(
            listOf("5-100", "6-120", "7-160", "8-190", "9-220", "10-260"),
            list.segments.map { it.url.substringAfterLast('/').removeSuffix(".m4s") }
        )
        assertEquals(listOf(2.0, 2.0, 3.0, 3.0, 4.0, 4.0), list.segments.map { it.durationSec })
        assertEquals(5L, list.mediaSequence)
        assertEquals(4.0, list.targetDurationSec, 0.0)
    }

    @Test
    fun `en vivo por tiempo la secuencia es el tiempo y no se reinicia al avanzar la ventana`() {
        fun live(media: String) = segmentsOf(
            oneVideo(
                """<SegmentTemplate timescale="1" media="$media"><SegmentTimeline><S t="700" d="5" r="1"/></SegmentTimeline></SegmentTemplate>""",
                """type="dynamic""""
            )
        )
        assertEquals(listOf(700L, 705L), live("#Time#.m4s").segments.map { it.sequence })
        assertEquals(listOf(1L, 2L), live("#Number#-#Time#.m4s").segments.map { it.sequence })
        assertTrue(live("#Time#.m4s").isLive)
    }

    @Test
    fun `los pedazos fijos llevan su tiempo y la ventana en vivo no pasa de ocho`() {
        val template = """<SegmentTemplate timescale="2" duration="10" startNumber="3" presentationTimeOffset="7" media="#Number#-#Time#"/>"""
        fun names(p: HlsMediaPlaylist) = p.segments.map { it.url.substringAfterLast('/') }

        val vod = segmentsOf(oneVideo(template))
        assertEquals(listOf("3-7", "4-17", "5-27", "6-37"), names(vod))
        assertEquals(listOf(3L, 4L, 5L, 6L), vod.segments.map { it.sequence })
        // Un resto de menos de 0,05 s no achica el último pedazo
        val almost = segmentsOf(oneVideo(template, """type="static" mediaPresentationDuration="PT15.04S""""))
        assertEquals(listOf(5.0, 5.0, 5.0, 5.0), almost.segments.map { it.durationSec })

        val live = oneVideo(template, """type="dynamic" availabilityStartTime="1970-01-01T00:00:00Z"""")
        assertEquals("recién empieza", listOf("3-7"), names(segmentsOf(live, 2.0)))
        assertEquals(listOf("3-7", "4-17"), names(segmentsOf(live, 10.0)))
        assertEquals((15L..22L).toList(), segmentsOf(live, 100.0).segments.map { it.sequence })
        assertEquals("22-197", names(segmentsOf(live, 100.0)).last())
    }

    /** La pista de video o audio que queda elegida entre [sets]. */
    private fun chosen(sets: String, choice: StreamChoice = StreamChoice()): DashManifest.SelectedDash {
        val xml = """<MPD type="static" mediaPresentationDuration="PT4S"><Period>$sets</Period></MPD>"""
            .replace("<Representation ", """<Representation bandwidth="5" """)
            .replace("</AdaptationSet>", """<SegmentTemplate duration="4" media="#RepresentationID#"/></AdaptationSet>""".replace('#', '$'))
        return DashManifest.selectAndBuild(DashManifest.parse(xml, "https://cdn.example.com/m.mpd"), choice) { _, _ -> ByteArray(0) }
    }

    private fun HlsMediaPlaylist?.track() = this?.segments?.first()?.url?.substringAfterLast('/')

    @Test
    fun `reconoce el tipo de pista por contenido, formato o codec`() {
        val video = """<AdaptationSet contentType="video"><Representation id="v" codecs="avc1.4d401f"/></AdaptationSet>"""
        for (track in listOf(
            """contentType="audio"><Representation id="a"/>""",
            """mimeType="audio/mp4"><Representation id="a"/>""",
            """><Representation id="a" codecs="mp4a.40.2"/>""",
            """><Representation id="a" codecs="ec-3"/>"""
        )) {
            assertEquals(track, "a", chosen("$video<AdaptationSet $track</AdaptationSet>").audioPlaylist.track())
        }
        for (track in listOf("""mimeType="video/mp4"><Representation id="v"/>""", """><Representation id="v" codecs="hvc1.1"/>""")) {
            assertEquals(track, "v", chosen("<AdaptationSet $track</AdaptationSet>").videoPlaylist.track())
        }
        for (track in listOf("""contentType="text"><Representation id="s"/>""", """mimeType="application/mp4"><Representation id="s" codecs="stpp"/>""")) {
            assertNull(track, chosen("$video<AdaptationSet $track</AdaptationSet>").audioPlaylist)
        }
    }

    @Test
    fun `elige el video que la tele puede mostrar`() {
        fun pick(max: Int?, vararg reps: String) = chosen(
            """<AdaptationSet contentType="video">${reps.joinToString("") { "<Representation $it/>" }}</AdaptationSet>""",
            StreamChoice(maxHeight = max)
        ).videoPlaylist.track()
        val hd = """id="hd" height="1080" codecs="avc1.6"""" + " "
        val sd = """id="sd" height="480" codecs="avc1.4"""" + " "
        assertEquals("sd", pick(720, hd, sd))
        assertEquals("el límite entra", "hd", pick(1080, hd.replace("codecs", "width=\"1920\" codecs"), sd.replace("id=\"sd\"", "id=\"a0\" ").replace("480", "1081")))
        assertEquals("si ninguno entra, el más chico", "sd", pick(240, hd, sd))
        assertEquals("AVC antes que otros", "sd", pick(1080, """id="h" height="1080" codecs="hvc1.1"""", sd))
    }

    @Test
    fun `el audio elegido se respeta y la audiodescripcion no se elige sola`() {
        val video = """<AdaptationSet contentType="video"><Representation id="v" codecs="avc1.4d401f"/></AdaptationSet>"""
        fun audio(id: String, lang: String, inner: String = "", codec: String = "mp4a.40.2") =
            """<AdaptationSet contentType="audio" lang="$lang">$inner<Representation id="$id" codecs="$codec"/></AdaptationSet>"""
        fun pick(sets: String, key: String? = null) = chosen(video + sets, StreamChoice(audioKey = key)).audioPlaylist.track()

        val both = audio("en", "en") + audio("es", "es")
        assertEquals("es", pick(both))
        assertEquals("en", pick(both, "en"))
        assertEquals("un nombre que ya no está cae al idioma", "en", pick(both, "en|comentarios"))
        for (described in listOf(
            """<Accessibility schemeIdUri="urn:mpeg:dash:role:2011" value="description"/>""",
            """<Accessibility schemeIdUri="urn:tva:metadata:cs:AudioPurposeCS:2007" value="1"/>"""
        )) {
            assertEquals(described, "es", pick(audio("ad", "es", described) + audio("es", "es")))
        }
        assertEquals("AAC antes que Dolby", "aac", pick(audio("ec3", "es", codec = "ec-3") + audio("aac", "es")))
        assertEquals("aac", pick(audio("aac", "es") + audio("ec3", "es", codec = "ec-3")))
    }
}
