package com.personal.castly.core.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsNativeProxyTest {

    @Test
    fun `parseRoute reconoce rutas validas y rechaza nombres invalidos`() {
        assertEquals(HlsNativeProxy.Route.Master, HlsNativeProxy.parseRoute("playlist.m3u8"))
        assertEquals(HlsNativeProxy.Route.VideoPlaylist, HlsNativeProxy.parseRoute("video.m3u8"))
        assertEquals(HlsNativeProxy.Route.AudioPlaylist, HlsNativeProxy.parseRoute("audio.m3u8"))
        assertEquals(HlsNativeProxy.Route.VideoSegment(12L, "ts"), HlsNativeProxy.parseRoute("seg_12.ts"))
        assertEquals(HlsNativeProxy.Route.VideoSegment(4L, "m4s"), HlsNativeProxy.parseRoute("seg_4.m4s"))
        assertEquals(HlsNativeProxy.Route.AudioSegment(9L, "aac"), HlsNativeProxy.parseRoute("aseg_9.aac"))
        assertEquals(HlsNativeProxy.Route.InitSegment("1A"), HlsNativeProxy.parseRoute("init_1A.mp4"))

        assertNull(HlsNativeProxy.parseRoute("../secret"))
        assertNull(HlsNativeProxy.parseRoute("seg_abc.ts"))
        assertNull(HlsNativeProxy.parseRoute("otra.m3u8"))
        assertNull(HlsNativeProxy.parseRoute("seg_1.executable"))
        assertNull(HlsNativeProxy.parseRoute("init_bad.m4s"))
    }

    @Test
    fun `renderMaster genera master con y sin pista de audio aparte`() {
        val vodPlaylist = HlsMediaPlaylist(
            targetDurationSec = 4.0,
            mediaSequence = 0L,
            segments = listOf(HlsSegment("https://cdn/0.ts", 4.0, 0L, null, null, false)),
            endList = true,
            initSegmentUrl = null
        )
        val noAudio = HlsNativeProxy.renderMaster(
            HlsStreamer.Prepared(
                mediaPlaylistUrl = "https://cdn/video.m3u8",
                playlist = vodPlaylist,
                variant = HlsVariant("https://cdn/video.m3u8", 1_800_000L, 720, null, null),
                audio = null
            )
        )
        assertTrue(noAudio.startsWith("#EXTM3U\n"))
        assertFalse(noAudio.contains("EXT-X-MEDIA:TYPE=AUDIO"))
        assertTrue(noAudio.contains("BANDWIDTH=1800000\n"))
        assertTrue(noAudio.endsWith("video.m3u8\n"))

        val audioPlaylist = HlsMediaPlaylist(
            targetDurationSec = 4.0,
            mediaSequence = 0L,
            segments = listOf(HlsSegment("https://cdn/a0.aac", 4.0, 0L, null, null, false)),
            endList = true,
            initSegmentUrl = null
        )
        val withAudio = HlsNativeProxy.renderMaster(
            HlsStreamer.Prepared(
                mediaPlaylistUrl = "https://cdn/video.m3u8",
                playlist = vodPlaylist,
                variant = null,
                audio = HlsStreamer.AudioTrack("https://cdn/audio.m3u8", audioPlaylist, init = null)
            )
        )
        assertTrue(withAudio.contains("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"Audio\",DEFAULT=YES,AUTOSELECT=YES,URI=\"audio.m3u8\""))
        assertTrue(withAudio.contains(",AUDIO=\"audio\"\n"))
    }

    @Test
    fun `renderMedia recorta VOD desde startOffsetSec y conserva vivos sin ENDLIST`() {
        val vod = HlsMediaPlaylist(
            targetDurationSec = 4.0,
            mediaSequence = 0L,
            segments = listOf(
                HlsSegment("https://cdn/s0.ts", 4.0, 0L, null, null, false),
                HlsSegment("https://cdn/s1.ts", 4.0, 1L, null, null, false),
                HlsSegment("https://cdn/s2.ts", 4.0, 2L, null, null, false),
                HlsSegment("https://cdn/s3.ts", 4.0, 3L, null, null, false)
            ),
            endList = true,
            initSegmentUrl = null
        )
        val state = HlsNativeProxy.State()
        val m3u8Vod = HlsNativeProxy.renderMedia(vod, startOffsetSec = 8.5, isAudio = false, state = state)
        assertTrue(m3u8Vod.contains("#EXT-X-VERSION:3\n"))
        assertTrue(m3u8Vod.contains("#EXT-X-PLAYLIST-TYPE:VOD\n"))
        assertTrue(m3u8Vod.contains("#EXT-X-MEDIA-SEQUENCE:2\n"))
        assertFalse(m3u8Vod.contains("seg_0.ts"))
        assertFalse(m3u8Vod.contains("seg_1.ts"))
        assertTrue(m3u8Vod.contains("seg_2.ts\n"))
        assertTrue(m3u8Vod.contains("seg_3.ts\n"))
        assertTrue(m3u8Vod.endsWith("#EXT-X-ENDLIST\n"))
        assertNull(state.videoSegments[0L])
        assertEquals("https://cdn/s2.ts", state.videoSegments[2L]?.url)

        val live = vod.copy(mediaSequence = 100L, endList = false, segments = vod.segments.mapIndexed { i, s -> s.copy(sequence = 100L + i) })
        val liveState = HlsNativeProxy.State()
        val m3u8Live = HlsNativeProxy.renderMedia(live, startOffsetSec = 9.0, isAudio = false, state = liveState)
        assertFalse(m3u8Live.contains("#EXT-X-PLAYLIST-TYPE:VOD"))
        assertFalse(m3u8Live.contains("#EXT-X-ENDLIST"))
        assertTrue(m3u8Live.contains("#EXT-X-MEDIA-SEQUENCE:100\n"))
        assertTrue(m3u8Live.contains("seg_100.ts\n"))
    }

    @Test
    fun `renderMedia maneja fMP4 con EXT-X-MAP deduplicado y mimeForSegmentExtension`() {
        val initA = HlsInitMap("https://cdn/initA.mp4", null)
        val initB = HlsInitMap("https://cdn/initB.mp4", 0L..511L)
        val playlist = HlsMediaPlaylist(
            targetDurationSec = 6.0,
            mediaSequence = 10L,
            segments = listOf(
                HlsSegment("https://cdn/10.m4s", 5.5, 10L, null, null, false, initMap = initA),
                HlsSegment("https://cdn/11.m4s", 5.5, 11L, null, null, false, initMap = initA),
                HlsSegment("https://cdn/12.m4s", 4.0, 12L, null, null, true, initMap = initB)
            ),
            endList = true,
            initSegmentUrl = initA.url
        )
        val state = HlsNativeProxy.State()
        val out = HlsNativeProxy.renderMedia(playlist, startOffsetSec = 0.0, isAudio = false, state = state)

        assertTrue(out.contains("#EXT-X-VERSION:7\n"))
        assertEquals(1, out.split("#EXT-X-MAP:URI=\"init_1.mp4\"").size - 1)
        assertTrue(out.contains("#EXT-X-DISCONTINUITY\n#EXT-X-MAP:URI=\"init_2.mp4\"\n"))
        assertTrue(out.contains("seg_10.m4s\n"))
        assertTrue(out.contains("seg_12.m4s\n"))
        assertEquals(initA.url, state.initMaps["1"]?.url)
        assertEquals(0L..511L, state.initMaps["2"]?.byteRange)

        assertEquals("video/mp2t", HlsNativeProxy.mimeForSegmentExtension("ts"))
        assertEquals("video/mp4", HlsNativeProxy.mimeForSegmentExtension("m4s"))
        assertEquals("video/mp4", HlsNativeProxy.mimeForSegmentExtension("mp4"))
        assertEquals("audio/aac", HlsNativeProxy.mimeForSegmentExtension("aac"))
        assertEquals("audio/mpeg", HlsNativeProxy.mimeForSegmentExtension("mp3"))
    }

    @Test
    fun `renderMedia numera de a uno un vivo cuyas secuencias son horas`() {
        fun live(from: Int) = HlsMediaPlaylist(
            targetDurationSec = 4.0,
            mediaSequence = 0L,
            segments = (from until from + 3).map {
                HlsSegment("https://cdn/$it.m4s", 4.0, 1_700_000_000_000L + it * 4_000L, null, null, false)
            },
            endList = false,
            initSegmentUrl = null
        )
        val state = HlsNativeProxy.State()
        fun render(from: Int): Pair<Long, List<Long>> {
            val text = HlsNativeProxy.renderMedia(live(from), 0.0, isAudio = false, state = state)
            val first = Regex("#EXT-X-MEDIA-SEQUENCE:(\\d+)").find(text)!!.groupValues[1].toLong()
            return first to Regex("seg_(\\d+)\\.").findAll(text).map { it.groupValues[1].toLong() }.toList()
        }
        val base = 1_700_000_000_000L
        assertEquals(base to listOf(base, base + 1, base + 2), render(0))
        // Al recargar, la ventana avanza uno y los que quedan conservan su número
        assertEquals(base + 1 to listOf(base + 1, base + 2, base + 3), render(1))
        assertEquals("https://cdn/3.m4s", state.videoSegments[base + 3]?.url)
    }

    @Test
    fun `la numeracion de un vivo nunca retrocede`() {
        fun segment(sequence: Long) = HlsSegment("https://cdn/$sequence.ts", 4.0, sequence, null, null, false)
        // Arranca con un solo segmento: todavía no se sabe si son horas o un contador
        val hours = HlsNativeProxy.Numbering()
        assertEquals(listOf(4_000L), hours.of(listOf(segment(4_000))))
        assertEquals(listOf(4_000L, 4_001L), hours.of(listOf(segment(4_000), segment(8_000))))
        // Un contador común con un hueco
        val counter = HlsNativeProxy.Numbering()
        assertEquals(listOf(500L, 501L, 502L), counter.of(listOf(segment(500), segment(501), segment(502))))
        assertEquals(listOf(501L, 502L, 503L), counter.of(listOf(segment(501), segment(502), segment(504))))
    }

    @Test
    fun `un vivo de horas no junta segmentos para siempre y sigue entregando los recientes`() {
        val state = HlsNativeProxy.State()
        for (from in 0L..5_000L) {
            val window = (from until from + 6).map { HlsSegment("https://cdn/$it.ts", 2.0, it, null, null, false) }
            HlsNativeProxy.renderMedia(HlsMediaPlaylist(2.0, from, window, endList = false, initSegmentUrl = null), 0.0, isAudio = false, state)
        }
        assertTrue("quedaron ${state.videoSegments.size}", state.videoSegments.size < 100)
        // Una TV atrasada dos minutos todavía encuentra lo que pide
        assertTrue((4_940L..5_005L).all { state.videoSegments.containsKey(it) })
    }
}
