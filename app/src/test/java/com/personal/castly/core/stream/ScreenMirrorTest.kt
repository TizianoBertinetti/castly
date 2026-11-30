package com.personal.castly.core.stream

import com.personal.castly.core.stream.lab.TsAnalyzer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ScreenMirrorTest {

    @After
    fun tearDown() {
        MediaStreamServer.stop()
    }

    @Test
    fun `ScreenMirrorMuxer descarta P previos al primer keyframe e inyecta SPS PPS en cada IDR`() {
        val muxer = ScreenMirrorMuxer(withAudio = false)
        val pFrame = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x11, 0x22)
        val spsPps = byteArrayOf(
            0, 0, 0, 1, 0x67, 0x42, 0xC0.toByte(), 0x1F,
            0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte()
        )
        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21)

        // P-frame antes de ver el primer keyframe: descartado
        assertNull(muxer.onVideoFrame(pFrame, ptsUs = 1_000_000L, isKeyframeFlag = false))

        // Config separado: cachea SPS/PPS sin emitir paquete
        muxer.onVideoConfig(spsPps)

        // Primer IDR sin SPS inline: debe emitir PAT + PMT + AUD + SPS/PPS + IDR alineado a 188B
        val keyOut = muxer.onVideoFrame(idr, ptsUs = 1_033_333L, isKeyframeFlag = true)
        assertNotNull(keyOut)
        val keyBytes = keyOut!!.bytes
        assertTrue(keyOut.isKeyframe)
        assertEquals(0, keyBytes.size % 188)
        for (i in keyBytes.indices step 188) assertEquals(0x47.toByte(), keyBytes[i])

        val report = TsAnalyzer.analyze(keyBytes)
        assertTrue(report.hasVideo)
        assertEquals(0, report.syncErrors)
        assertTrue(containsSubarray(keyBytes, byteArrayOf(0x67, 0x42, 0xC0.toByte(), 0x1F)))
        assertTrue(containsSubarray(keyBytes, byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())))

        // P-frame posterior: aceptado y empaquetado sin repetir PAT/PMT en cada P
        val pOut = muxer.onVideoFrame(pFrame, ptsUs = 1_066_666L, isKeyframeFlag = false)
        assertNotNull(pOut)
        assertFalse(pOut!!.isKeyframe)
        assertEquals(0, pOut.bytes.size % 188)
        assertEquals(0, TsAnalyzer.analyze(pOut.bytes).syncErrors)
    }

    @Test
    fun `ScreenMirrorMuxer genera header ADTS valido y empaqueta audio solo tras keyframe`() {
        val header = ScreenMirrorMuxer.buildAdtsHeader(sampleRate = 44_100, channelCount = 2, payloadSize = 100)
        assertEquals(7, header.size)
        assertEquals(0xFF, header[0].toInt() and 0xFF)
        assertEquals(0xF1, header[1].toInt() and 0xFF)
        val frameLength = ((header[3].toInt() and 0x03) shl 11) or
            ((header[4].toInt() and 0xFF) shl 3) or
            ((header[5].toInt() and 0xE0) shr 5)
        assertEquals(107, frameLength)

        val muxer = ScreenMirrorMuxer(withAudio = true)
        val rawAac = ByteArray(128) { 0x5A }
        // Audio antes del primer keyframe de video: descartado para evitar desync
        assertNull(muxer.onAudioFrame(rawAac, ptsUs = 1_000_000L, sampleRate = 44_100, channelCount = 2))

        val idrWithConfig = byteArrayOf(
            0, 0, 0, 1, 0x67, 0x42, 0xC0.toByte(), 0x1F,
            0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte(),
            0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21
        )
        val videoTs = muxer.onVideoFrame(idrWithConfig, ptsUs = 1_000_000L, isKeyframeFlag = true)!!.bytes
        val audioTs = muxer.onAudioFrame(rawAac, ptsUs = 1_020_000L, sampleRate = 44_100, channelCount = 2)
        assertNotNull(audioTs)
        assertEquals(0, audioTs!!.size % 188)

        val report = TsAnalyzer.analyze(videoTs + audioTs)
        assertTrue(report.hasVideo && report.hasAudio)
        assertEquals(0, report.syncErrors)
    }

    @Test
    fun `ScreenMirrorMuxer respeta length en buffers reutilizados con bytes sobrantes`() {
        val muxer = ScreenMirrorMuxer(withAudio = true)
        val scratch = ByteArray(256) { 0xEE.toByte() }

        val spsPps = byteArrayOf(
            0, 0, 0, 1, 0x67, 0x42, 0xC0.toByte(), 0x1F,
            0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte()
        )
        System.arraycopy(spsPps, 0, scratch, 0, spsPps.size)
        muxer.onVideoConfig(scratch, length = spsPps.size)

        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21)
        System.arraycopy(idr, 0, scratch, 0, idr.size)
        val keyOut = muxer.onVideoFrame(scratch, length = idr.size, ptsUs = 1_000_000L, isKeyframeFlag = true)
        assertNotNull(keyOut)
        assertFalse(containsSubarray(keyOut!!.bytes, byteArrayOf(0xEE.toByte(), 0xEE.toByte(), 0xEE.toByte(), 0xEE.toByte())))

        val pFrame = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x11, 0x22)
        System.arraycopy(pFrame, 0, scratch, 0, pFrame.size)
        val pOut = muxer.onVideoFrame(scratch, length = pFrame.size, ptsUs = 1_033_333L, isKeyframeFlag = false)
        assertNotNull(pOut)
        assertFalse(containsSubarray(pOut!!.bytes, byteArrayOf(0xEE.toByte(), 0xEE.toByte(), 0xEE.toByte(), 0xEE.toByte())))

        for (i in 0 until 64) scratch[i] = 0x5A
        val audioOut = muxer.onAudioFrame(scratch, length = 64, ptsUs = 1_040_000L, sampleRate = 44_100, channelCount = 2)
        assertNotNull(audioOut)
        assertFalse(containsSubarray(audioOut!!, byteArrayOf(0xEE.toByte(), 0xEE.toByte(), 0xEE.toByte(), 0xEE.toByte())))

        val report = TsAnalyzer.analyze(keyOut.bytes + pOut.bytes + audioOut)
        assertTrue(report.hasVideo && report.hasAudio)
        assertEquals(0, report.syncErrors)
    }

    @Test
    fun `computeTargetSize respeta multiplos de 16 en vertical y horizontal`() {
        val (pw, ph) = ScreenMirrorMuxer.computeTargetSize(1080, 2400, 720)
        assertEquals(0, pw % 16)
        assertEquals(0, ph % 16)
        assertEquals(576, pw)
        assertEquals(1280, ph)

        val (lw, lh) = ScreenMirrorMuxer.computeTargetSize(2400, 1080, 540)
        assertEquals(0, lw % 16)
        assertEquals(0, lh % 16)
        assertEquals(960, lw)
        assertEquals(432, lh)
    }

    @Test
    fun `orientedSize intercambia dimensiones en rotaciones de 90 y 270 grados`() {
        // Teléfono vertical natural (1080x2400) rotado 0/90/180/270
        assertEquals(1080 to 2400, ScreenMirrorMuxer.orientedSize(1080, 2400, rotation = 0))
        assertEquals(2400 to 1080, ScreenMirrorMuxer.orientedSize(1080, 2400, rotation = 1))
        assertEquals(1080 to 2400, ScreenMirrorMuxer.orientedSize(1080, 2400, rotation = 2))
        assertEquals(2400 to 1080, ScreenMirrorMuxer.orientedSize(1080, 2400, rotation = 3))

        val (rotW, rotH) = ScreenMirrorMuxer.orientedSize(1080, 2400, rotation = 1)
        assertEquals(1280 to 576, ScreenMirrorMuxer.computeTargetSize(rotW, rotH, 720))

        // Tablet horizontal natural (2560x1600) rotada a vertical
        assertEquals(2560 to 1600, ScreenMirrorMuxer.orientedSize(2560, 1600, rotation = 0))
        assertEquals(1600 to 2560, ScreenMirrorMuxer.orientedSize(2560, 1600, rotation = 1))
        assertEquals(1600 to 2560, ScreenMirrorMuxer.orientedSize(2560, 1600, rotation = 3))
    }

    @Test
    fun `ScreenMirrorMuxer onVideoReset descarta P viejos aplica nuevo SPS PPS y mantiene audio y continuidad TS`() {
        val muxer = ScreenMirrorMuxer(withAudio = true)
        val spsV1 = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0xC0.toByte(), 0x1E, 0xAA.toByte(), 0x01)
        val idrV1 = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21)
        val pFrame = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x11, 0x22)
        val rawAac = ByteArray(96) { 0x4C }

        muxer.onVideoConfig(spsV1)
        val seg1 = muxer.onVideoFrame(idrV1, ptsUs = 1_000_000L, isKeyframeFlag = true)!!.bytes
        val seg2 = muxer.onVideoFrame(pFrame, ptsUs = 1_033_333L, isKeyframeFlag = false)!!.bytes
        val aud1 = muxer.onAudioFrame(rawAac, ptsUs = 1_040_000L, sampleRate = 44_100, channelCount = 2)!!

        // Rotación: reinicia la cabecera esperada sin cortar el audio ni el TS
        muxer.onVideoReset()

        // Audio sigue saliendo mientras esperamos el nuevo keyframe de la orientación rotada
        val audDuringRotate = muxer.onAudioFrame(rawAac, ptsUs = 1_060_000L, sampleRate = 44_100, channelCount = 2)
        assertNotNull(audDuringRotate)

        // P-frame residual del tamaño anterior: descartado tras reset
        assertNull(muxer.onVideoFrame(pFrame, ptsUs = 1_066_666L, isKeyframeFlag = false))

        // Nuevo SPS + IDR de la nueva orientación (sin PAT/SPS viejo pegado)
        val spsV2 = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0xC0.toByte(), 0x1F, 0xBB.toByte(), 0x02)
        val idrV2 = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0x42)
        muxer.onVideoConfig(spsV2)
        // Incluye retroceso simulado de PTS del nuevo encoder: el muxer debe mantener monotonía
        val seg3 = muxer.onVideoFrame(idrV2, ptsUs = 500_000L, isKeyframeFlag = true)!!.bytes
        assertTrue(containsSubarray(seg3, byteArrayOf(0x67, 0x42, 0xC0.toByte(), 0x1F, 0xBB.toByte(), 0x02)))
        assertFalse(containsSubarray(seg3, byteArrayOf(0x67, 0x42, 0xC0.toByte(), 0x1E, 0xAA.toByte(), 0x01)))

        val fullTs = seg1 + seg2 + aud1 + audDuringRotate!! + seg3
        val report = TsAnalyzer.analyze(fullTs)
        assertTrue(report.hasVideo && report.hasAudio)
        assertEquals(0, report.syncErrors)
        assertEquals(0, report.totalCcErrors)
        assertTrue(report.jumps.isEmpty())
    }

    @Test
    fun `ScreenMirrorHub espera keyframe pide sync entrega keepalive y cierra limpio`() {
        val keyRequested = AtomicInteger()
        val hub = ScreenMirrorHub(keepaliveMs = 80L).apply {
            onRequestKeyframe = { keyRequested.incrementAndGet() }
        }
        val stream = hub.openStream(AtomicBoolean(false), readTimeoutMs = 2_000L)
        assertEquals(1, keyRequested.get())

        val muxer = ScreenMirrorMuxer(withAudio = false)
        val idr = byteArrayOf(
            0, 0, 0, 1, 0x67, 0x42, 0xC0.toByte(), 0x1F,
            0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21
        )
        val firstTs = muxer.onVideoFrame(idr, ptsUs = 500_000L, isKeyframeFlag = true)!!
        hub.publish(firstTs.bytes, isKeyframe = true)

        assertTrue(stream.awaitData(1_000L))
        val firstBuf = ByteArray(firstTs.bytes.size)
        var read = 0
        while (read < firstBuf.size) {
            val n = stream.read(firstBuf, read, firstBuf.size - read)
            assertTrue(n > 0)
            read += n
        }
        assertEquals(0x47.toByte(), firstBuf[0])

        // Con la pantalla estática (sin publish), tras ~80 ms debe entregar un paquete TS nulo (188 B)
        val keepaliveBuf = ByteArray(188)
        val kRead = stream.read(keepaliveBuf, 0, keepaliveBuf.size)
        assertEquals(188, kRead)
        assertEquals(0x47.toByte(), keepaliveBuf[0])
        assertEquals(0x1F.toByte(), keepaliveBuf[1])
        assertEquals(0xFF.toByte(), keepaliveBuf[2])

        hub.close("fin del test")
        assertEquals(-1, stream.read(keepaliveBuf, 0, keepaliveBuf.size))
    }

    @Test
    fun `MediaStreamServer sirve HEAD y stream vivo TS para SCREEN_MIRROR`() {
        val port = MediaStreamServer.start(UpstreamClient())
        val hub = ScreenMirrorHub(keepaliveMs = 5_000L)
        val muxer = ScreenMirrorMuxer(withAudio = false)
        val key = muxer.onVideoFrame(
            byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0xC0.toByte(), 0x1F, 0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21),
            ptsUs = 200_000L,
            isKeyframeFlag = true
        )!!
        hub.publish(key.bytes, isKeyframe = true)

        val session = MediaStreamServer.prepareScreenMirror(hub)
        val path = URL(MediaStreamServer.urlFor(session)).file
        assertTrue(path.endsWith("/screen.ts"))

        // HEAD responde headers DLNA streaming sin cerrar el hub
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", port), 3_000)
            s.soTimeout = 5_000
            s.getOutputStream().write("HEAD $path HTTP/1.1\r\nHost: tv\r\nConnection: close\r\n\r\n".toByteArray())
            val input = s.getInputStream()
            val status = readLine(input)
            val headers = readHeaders(input)
            assertTrue(status.contains("200 OK"))
            assertEquals("video/mpeg", headers["content-type"])
            assertEquals("Streaming", headers["transfermode.dlna.org"])
        }

        // GET recibe el keyframe TS y termina limpio al cerrar el hub
        val body = Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", port), 3_000)
            s.soTimeout = 5_000
            s.getOutputStream().write("GET $path HTTP/1.1\r\nHost: tv\r\nConnection: close\r\n\r\n".toByteArray())
            val input = s.getInputStream()
            val status = readLine(input)
            assertTrue(status.contains("200 OK"))
            readHeaders(input)
            val received = ByteArray(key.bytes.size)
            var got = 0
            while (got < received.size) {
                val n = input.read(received, got, received.size - got)
                if (n < 0) break
                got += n
            }
            assertEquals(key.bytes.size, got)
            hub.close()
            received
        }
        assertEquals(0, TsAnalyzer.analyze(body).syncErrors)
    }

    private fun containsSubarray(haystack: ByteArray, needle: ByteArray): Boolean {
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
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

    private fun readHeaders(input: InputStream): Map<String, String> =
        generateSequence { readLine(input).takeIf { it.isNotEmpty() } }
            .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
}
