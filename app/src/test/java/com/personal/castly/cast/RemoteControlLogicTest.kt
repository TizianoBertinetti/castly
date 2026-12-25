package com.personal.castly.cast

import com.personal.castly.core.stream.HlsPlaylist
import com.personal.castly.core.stream.HlsStreamer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteControlLogicTest {

    @Test
    fun `parseUpnpTimeOrNull acepta los formatos que devuelven los TVs`() {
        assertEquals(0L, DlnaController.parseUpnpTimeOrNull("0:00:00"))
        assertEquals(125_000L, DlnaController.parseUpnpTimeOrNull("0:02:05"))
        assertEquals(3_723_500L, DlnaController.parseUpnpTimeOrNull("01:02:03.500"))
        assertNull(DlnaController.parseUpnpTimeOrNull("NOT_IMPLEMENTED"))
        assertNull(DlnaController.parseUpnpTimeOrNull(null))
    }

    private val vod = HlsPlaylist.parseMedia(
        """
        #EXTM3U
        #EXT-X-TARGETDURATION:10
        #EXT-X-MEDIA-SEQUENCE:100
        #EXTINF:10,
        a.ts
        #EXTINF:10,
        b.ts
        #EXTINF:6,
        c.ts
        #EXT-X-ENDLIST
        """.trimIndent(),
        "https://cdn.example.com/v/index.m3u8"
    )

    @Test
    fun `segmentAt elige el segmento que contiene el tiempo pedido`() {
        assertEquals(HlsStreamer.Companion.SegmentStart(100, 0.0), HlsStreamer.segmentAt(vod, 0.0))
        assertEquals(HlsStreamer.Companion.SegmentStart(101, 10.0), HlsStreamer.segmentAt(vod, 15.5))
        assertEquals(HlsStreamer.Companion.SegmentStart(102, 20.0), HlsStreamer.segmentAt(vod, 20.0))
    }

    @Test
    fun `segmentAt mas alla del final cae en el ultimo segmento`() {
        assertEquals(HlsStreamer.Companion.SegmentStart(102, 20.0), HlsStreamer.segmentAt(vod, 999.0))
    }
}
