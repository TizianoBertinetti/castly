package com.personal.castly.cast

import com.personal.castly.cast.CastV2Protocol.CastJson
import com.personal.castly.cast.CastV2Protocol.CastJson.asList
import com.personal.castly.cast.CastV2Protocol.CastJson.asObj
import com.personal.castly.cast.CastV2Protocol.CastJson.bool
import com.personal.castly.cast.CastV2Protocol.CastJson.int
import com.personal.castly.cast.CastV2Protocol.CastJson.str
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

class CastV2ProtocolTest {

    @Test
    fun `protobuf CastMessage preserva campos required en cero y soporta framing`() {
        val msg = CastV2Protocol.CastMessage(
            sourceId = "sender-0",
            destinationId = "receiver-0",
            namespace = CastV2Protocol.NS_RECEIVER,
            payloadUtf8 = """{"type":"GET_STATUS","requestId":7}"""
        )
        val raw = CastV2Protocol.encode(msg)
        // Tag 1 (0x08) + 0x00 siempre presentes en proto2 aunque protocolVersion sea 0
        assertEquals(0x08, raw[0].toInt() and 0xFF)
        assertEquals(0x00, raw[1].toInt() and 0xFF)
        assertTrue(raw.indices.any { i -> i + 1 < raw.size && raw[i].toInt() == 0x28 && raw[i + 1].toInt() == 0x00 })

        val out = ByteArrayOutputStream()
        CastV2Protocol.writeFramed(out, msg)
        val input = ByteArrayInputStream(out.toByteArray())
        val decoded = CastV2Protocol.readFramed(input)
        assertEquals(msg, decoded)
        assertNull(CastV2Protocol.readFramed(input))
    }

    @Test
    fun `protobuf decode salta campos desconocidos y readFramed rechaza tramas invalidas`() {
        val base = CastV2Protocol.encode(
            CastV2Protocol.CastMessage(
                sourceId = "s",
                destinationId = "d",
                namespace = CastV2Protocol.NS_HEARTBEAT,
                payloadUtf8 = """{"type":"PING"}"""
            )
        )
        // Agregar campo 15 varint (tag 0x78, val 0x01) y campo 16 bytes (tag 0x82 0x01, len 2, "ok")
        val withExtras = base + byteArrayOf(0x78, 0x01, 0x82.toByte(), 0x01, 0x02, 'o'.code.toByte(), 'k'.code.toByte())
        val decoded = CastV2Protocol.decode(withExtras)
        assertEquals("s", decoded.sourceId)
        assertEquals("""{"type":"PING"}""", decoded.payloadUtf8)

        val binaryMsg = CastV2Protocol.CastMessage(
            sourceId = "s",
            destinationId = "d",
            namespace = "urn:x-test",
            payloadBinary = byteArrayOf(1, 2, 3, 4),
            payloadType = CastV2Protocol.PAYLOAD_BINARY
        )
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), CastV2Protocol.decode(CastV2Protocol.encode(binaryMsg)).payloadBinary)

        val oversizedHeader = byteArrayOf(0x01, 0x00, 0x00, 0x00) // 16 MiB > MAX_FRAME_BYTES
        val threw = runCatching { CastV2Protocol.readFramed(ByteArrayInputStream(oversizedHeader)) }.exceptionOrNull()
        assertTrue(threw is IOException)
    }

    @Test
    fun `CastJson parsers y builders de receiver media y load construyen estructura completa`() {
        val encodedLoad = CastV2Protocol.loadJson(
            requestId = 9,
            contentUrl = "http://192.168.0.10:46000/abc/playlist.m3u8",
            contentType = "application/x-mpegurl",
            title = "Película \"2026\"\nEspañol",
            isLive = false,
            startTimeSec = 12.5,
            hlsSegmentFormat = "ts",
            subtitlesVttUrl = "http://192.168.0.10:46000/abc/sub.vtt"
        )
        val parsed = CastJson.parseObject(encodedLoad)!!
        assertEquals("LOAD", parsed.str("type"))
        assertEquals(9, parsed.int("requestId"))
        assertEquals(true, parsed.bool("autoplay"))
        assertEquals(12.5, CastJson.run { parsed.double("currentTime") }!!, 0.001)
        assertEquals(listOf(1L), parsed["activeTrackIds"].asList())

        val media = parsed["media"].asObj()!!
        assertEquals("BUFFERED", media.str("streamType"))
        assertEquals("ts", media.str("hlsSegmentFormat"))
        assertEquals("mpeg2_ts", media.str("hlsVideoSegmentFormat"))
        assertEquals("Película \"2026\"\nEspañol", media["metadata"].asObj()?.str("title"))
        val track = media["tracks"].asList()?.singleOrNull()?.asObj()!!
        assertEquals("text/vtt", track.str("trackContentType"))
        assertEquals("http://192.168.0.10:46000/abc/sub.vtt", track.str("trackContentId"))

        val fmp4Load = CastJson.parseObject(
            CastV2Protocol.loadJson(
                requestId = 10,
                contentUrl = "http://192.168.0.10:46000/xyz/playlist.m3u8",
                contentType = "application/x-mpegurl",
                title = "Live",
                isLive = true,
                hlsSegmentFormat = "fmp4"
            )
        )!!
        assertNull(fmp4Load["currentTime"])
        assertEquals("LIVE", fmp4Load["media"].asObj()?.str("streamType"))
        assertEquals("fmp4", fmp4Load["media"].asObj()?.str("hlsVideoSegmentFormat"))
    }

    @Test
    fun `parsers receiverStatus y mediaStatus traducen estados y errores correctamente`() {
        val receiverJson = CastJson.parseObject(
            """
            {
              "type":"RECEIVER_STATUS",
              "requestId":3,
              "status":{
                "volume":{"level":0.746,"muted":true},
                "applications":[
                  {"appId":"OtherApp","sessionId":"s0","transportId":"t0"},
                  {"appId":"CC1AD845","sessionId":"s1","transportId":"web-99"}
                ]
              }
            }
            """.trimIndent()
        )!!
        val rec = CastV2Protocol.parseReceiverStatus(receiverJson)!!
        assertEquals(75, rec.volumeLevel)
        assertEquals(true, rec.muted)
        assertEquals("CC1AD845", rec.appId)
        assertEquals("s1", rec.sessionId)
        assertEquals("web-99", rec.transportId)

        val playingJson = CastJson.parseObject(
            """
            {
              "type":"MEDIA_STATUS",
              "status":[
                {
                  "mediaSessionId":42,
                  "playerState":"PAUSED",
                  "currentTime":18.5,
                  "media":{"contentId":"http://192.168.0.10:46000/id/video.mp4","duration":120.25}
                }
              ]
            }
            """.trimIndent()
        )!!
        val media = CastV2Protocol.parseMediaStatus(playingJson)!!
        assertEquals(42L, media.mediaSessionId)
        assertEquals(18_500L, media.currentTimeMs)
        assertEquals(120_250L, media.durationMs)
        assertEquals("PAUSED_PLAYBACK", CastV2Protocol.toTransportInfo(media).state)

        val errJson = CastJson.parseObject(
            """{"type":"MEDIA_STATUS","status":[{"mediaSessionId":42,"playerState":"IDLE","idleReason":"ERROR"}]}"""
        )!!
        val errTransport = CastV2Protocol.toTransportInfo(CastV2Protocol.parseMediaStatus(errJson))
        assertEquals("STOPPED", errTransport.state)
        assertEquals("ERROR_OCCURRED", errTransport.status)
    }

    @Test
    fun `locationUrl isLocalCastHost y parseTxtAttributes filtran solo receptores Cast locales con video`() {
        val loc = CastV2Protocol.buildLocationUrl("192.168.0.44", 8009, "id-1", "TV Comedor", "Chromecast HD")
        val ep = CastV2Protocol.parseLocationUrl(loc)!!
        assertEquals("192.168.0.44", ep.host)
        assertEquals(8009, ep.port)
        assertEquals("id-1", ep.deviceId)
        assertEquals("TV Comedor", ep.friendlyName)
        assertEquals("Chromecast HD", ep.modelName)

        assertTrue(CastV2Protocol.isLocalCastHost("127.0.0.1"))
        assertTrue(CastV2Protocol.isLocalCastHost("10.0.1.5"))
        assertTrue(CastV2Protocol.isLocalCastHost("172.16.0.1"))
        assertTrue(CastV2Protocol.isLocalCastHost("192.168.1.99"))
        assertTrue(CastV2Protocol.isLocalCastHost("[fe80::1%wlan0]"))
        assertFalse(CastV2Protocol.isLocalCastHost("8.8.8.8"))
        assertFalse(CastV2Protocol.isLocalCastHost("172.32.0.1"))
        assertFalse(CastV2Protocol.isLocalCastHost("192.168.999.1"))
        assertFalse(CastV2Protocol.isLocalCastHost("evil.example.com"))
        assertNull(CastV2Protocol.parseLocationUrl("cast://8.8.8.8:8009?fn=Hack"))

        val videoDev = ChromecastDiscovery.parseTxtAttributes(
            attributes = mapOf(
                "fn" to "Living Chromecast".toByteArray(),
                "md" to "Chromecast with Google TV".toByteArray(),
                "id" to "uuid-tv-1".toByteArray(),
                "ca" to "4101".toByteArray()
            ),
            host = "192.168.0.88",
            port = 8009,
            serviceName = "Chromecast-uuid"
        )
        assertNotNull(videoDev)
        assertEquals("chromecast:uuid-tv-1", videoDev!!.id)
        assertEquals("Living Chromecast", videoDev.friendlyName)
        assertEquals("Google Cast", videoDev.manufacturer)

        val audioOnlySpeaker = ChromecastDiscovery.parseTxtAttributes(
            attributes = mapOf(
                "fn" to "Parlante Cocina".toByteArray(),
                "md" to "Nest Mini".toByteArray(),
                "id" to "uuid-spk-1".toByteArray(),
                "ca" to "4".toByteArray()
            ),
            host = "192.168.0.89",
            port = 8009,
            serviceName = "Nest-Mini"
        )
        assertNull(audioOnlySpeaker)
    }
}
