package com.personal.castly.core.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [TsContinuity] con paquetes MPEG-TS armados a mano: sin ffmpeg ni archivos de prueba. */
class TsContinuityTest {

    private val video = 0x100
    private val audio = 0x101

    /** Paquete de 188 bytes con payload; si [pts] no es null, empieza un PES con ese PTS. */
    private fun packet(pid: Int, cc: Int, pts: Long? = null): ByteArray {
        val p = ByteArray(188) { 0xFF.toByte() }
        p[0] = 0x47
        p[1] = (((if (pts != null) 0x40 else 0) or (pid shr 8)) and 0xFF).toByte()
        p[2] = (pid and 0xFF).toByte()
        p[3] = (0x10 or (cc and 0x0F)).toByte() // solo payload
        if (pts != null) {
            val pes = 4
            p[pes] = 0; p[pes + 1] = 0; p[pes + 2] = 1
            p[pes + 3] = if (pid == video) 0xE0.toByte() else 0xC0.toByte()
            p[pes + 4] = 0; p[pes + 5] = 0
            p[pes + 6] = 0x80.toByte()
            p[pes + 7] = 0x80.toByte() // solo PTS
            p[pes + 8] = 5
            p[pes + 9] = 0x20
            TsContinuity.writeTs(p, pes + 9, pts)
        }
        return p
    }

    private fun segment(vararg packets: ByteArray): ByteArray =
        packets.fold(ByteArray(0)) { acc, p -> acc + p }

    private fun cc(seg: ByteArray, index: Int) = seg[index * 188 + 3].toInt() and 0x0F
    private fun pts(seg: ByteArray, index: Int) = TsContinuity.readTs(seg, index * 188 + 13)

    @Test
    fun timestampRoundTripsThrough33Bits() {
        val buf = ByteArray(5) { 0x20 }
        for (ts in listOf(0L, 1L, 90_000L, 123_456_789L, (1L shl 33) - 1)) {
            TsContinuity.writeTs(buf, 0, ts)
            assertEquals(ts, TsContinuity.readTs(buf, 0))
        }
    }

    @Test
    fun continuityCountersKeepGoingAcrossSegmentsThatRestartThem() {
        val ts = TsContinuity()
        val first = ts.process(segment(packet(video, 0, 0), packet(video, 1), packet(video, 2)), false)
        // El empaquetador reinicia el contador en cada segmento
        val second = ts.process(segment(packet(video, 0, 9_000), packet(video, 1)), false)

        assertEquals(listOf(0, 1, 2), (0..2).map { cc(first, it) })
        assertEquals(listOf(3, 4), (0..1).map { cc(second, it) })
    }

    @Test
    fun countersAreTrackedPerPidAndWrapAt16() {
        val ts = TsContinuity()
        val packets = (0 until 20).flatMap { listOf(packet(video, 0), packet(audio, 0)) }
        val out = ts.process(segment(*packets.toTypedArray()), false)
        for (i in packets.indices) assertEquals((i / 2) % 16, cc(out, i))
    }

    @Test
    fun contiguousSegmentsKeepTheirTimestamps() {
        val ts = TsContinuity()
        ts.process(segment(packet(video, 0, 90_000), packet(video, 1, 93_000)), false)
        val next = ts.process(segment(packet(video, 0, 96_000)), false)
        assertEquals(96_000L, pts(next, 0))
    }

    @Test
    fun discontinuityContinuesRightAfterTheLastSentTime() {
        val ts = TsContinuity()
        ts.process(segment(packet(video, 0, 900_000), packet(video, 1, 903_000)), false)
        // Publicidad insertada: los tiempos vuelven a empezar
        val ad = ts.process(segment(packet(video, 0, 0), packet(video, 1, 3_000)), true)

        val first = pts(ad, 0)
        assertTrue("sigue después de lo enviado ($first)", first > 903_000L)
        assertTrue("sin hueco grande ($first)", first - 903_000L < 10_000L)
        assertEquals(3_000L, pts(ad, 1) - first)
    }

    @Test
    fun unannouncedJumpBackIsTreatedAsDiscontinuity() {
        val ts = TsContinuity()
        ts.process(segment(packet(video, 0, 5_000_000), packet(video, 1, 5_003_000)), false)
        val next = ts.process(segment(packet(video, 0, 100)), false)
        assertTrue(pts(next, 0) > 5_003_000L)
    }

    @Test
    fun garbageBeforeSyncByteIsSkipped() {
        val ts = TsContinuity()
        val out = ts.process(byteArrayOf(1, 2, 3) + packet(video, 7, 0) + packet(video, 7), false)
        assertEquals(7, out[3 + 3].toInt() and 0x0F)
        assertEquals(8, out[3 + 188 + 3].toInt() and 0x0F)
    }

    @Test
    fun thirtyThreeBitWrapMaintainsContinuityAndTracking() {
        val wrap = (1L shl 33) - 1L
        val ts = TsContinuity()
        val seg1 = ts.process(segment(packet(video, 0, wrap - 6_000), packet(video, 1, wrap - 3_000)), false)
        assertEquals(wrap - 6_000, pts(seg1, 0))

        // Cruza el reinicio de 33 bits sin salto espurio
        val seg2 = ts.process(segment(packet(video, 0, 0L), packet(video, 1, 3_000L)), false)
        assertEquals(0L, pts(seg2, 0))
        assertEquals(3_000L, pts(seg2, 1))

        // Una discontinuidad después del wrap sigue el avance real (> 3_000L), no quedó congelada antes del wrap
        val seg3 = ts.process(segment(packet(video, 0, 0L)), true)
        val shifted = pts(seg3, 0)
        assertTrue("debería continuar tras el 3_000 ($shifted)", shifted in 4_000L..10_000L)
    }

    @Test
    fun splitPesHeaderNearPacketEndDoesNotCorruptNextPacket() {
        // Campo de adaptación largo (173 bytes) deja solo 10 bytes antes del fin del paquete 0 (offset 178..187)
        val p0 = ByteArray(188) { 0xFF.toByte() }
        p0[0] = 0x47
        p0[1] = (0x40 or (video shr 8)).toByte()
        p0[2] = (video and 0xFF).toByte()
        p0[3] = 0x30.toByte() // afc=3 (adaptation + payload)
        p0[4] = 173.toByte()
        p0[5] = 0x00 // sin PCR
        val pes = 178
        p0[pes] = 0; p0[pes + 1] = 0; p0[pes + 2] = 1
        p0[pes + 3] = 0xE0.toByte()
        p0[pes + 6] = 0x80.toByte()
        p0[pes + 7] = 0x80.toByte() // flags=2 (PTS)
        p0[pes + 8] = 5
        p0[pes + 9] = 0x21

        val p1 = packet(video, 1, 90_000)
        val p1Before = p1.copyOfRange(0, 12)
        val ts = TsContinuity()
        // Con un desplazamiento distinto de cero, reescribir el PTS partido cambiaría bytes del que sigue
        ts.process(segment(packet(video, 0, 900_000)), false)
        val out = ts.process(segment(p0, p1), true)
        for (k in p1Before.indices) {
            if (k == 3) continue // solo el CC se renumera
            assertEquals("byte $k del siguiente paquete", p1Before[k], out[188 + k])
        }
    }

    @Test
    fun resyncsBeforeReadingFirstTimestampWithLeadingGarbage() {
        val ts = TsContinuity()
        // Dos segmentos continuos seguidos por un salto después de 3 bytes de basura previa al primer 0x47
        ts.process(segment(packet(video, 0, 900_000), packet(video, 1, 903_000)), false)
        val corrupted = byteArrayOf(0x12, 0x34, 0x56) + segment(packet(video, 0, 100), packet(video, 1, 3_100))
        val out = ts.process(corrupted, false)
        // Si firstTime hubiera empezado mal, no detectaba el salto atrás a 100 y dejaba pts=100
        val shifted = TsContinuity.readTs(out, 3 + 13)
        assertTrue("debería detectar discontinuity tras basura previa ($shifted)", shifted > 903_000L)
    }

    @Test
    fun pcrIsShiftedTogetherWithPts() {
        // Paquete con PCR en el campo de adaptación y un PES con PTS a continuación
        fun withPcr(pcr: Long, pts: Long): ByteArray {
            val p = ByteArray(188) { 0xFF.toByte() }
            val head = byteArrayOf(
                0x47, (0x40 or (video shr 8)).toByte(), video.toByte(), 0x30, 7, 0x10,
                (pcr shr 25).toByte(), (pcr shr 17).toByte(), (pcr shr 9).toByte(), (pcr shr 1).toByte(),
                (((pcr and 1L).toInt() shl 7) or 0x7E).toByte(), 0,
                0, 0, 1, 0xE0.toByte(), 0, 0, 0x80.toByte(), 0x80.toByte(), 5
            )
            head.copyInto(p)
            p[head.size] = 0x20
            TsContinuity.writeTs(p, head.size, pts)
            return p
        }
        fun pcrOf(d: ByteArray) = (6..9).fold(0L) { acc, i -> (acc shl 8) or (d[i].toLong() and 0xFF) } * 2 +
            ((d[10].toInt() and 0x80) shr 7)

        val ts = TsContinuity()
        ts.process(segment(packet(video, 0, 900_000)), false)
        val out = ts.process(withPcr(pcr = 100_001, pts = 103_001), true)
        val pts = TsContinuity.readTs(out, 21)
        assertTrue("el PTS sigue después de lo enviado ($pts)", pts > 900_000L)
        assertEquals(3_000L, pts - pcrOf(out))
        // Todos los bits del reloj, no solo los más bajos
        for (pcr in listOf(0x1_5555_5555L, 0xAAAA_AAABL)) {
            val moved = sentUntil906000().process(withPcr(pcr, pcr + 3_000), true)
            assertEquals(903_900L, pcrOf(moved))
            assertEquals(906_900L, TsContinuity.readTs(moved, 21))
        }
    }

    /** Como [packet], pero con decodificación y presentación distintas y el tipo de flujo que se pida. */
    private fun packetWithDts(pid: Int, pts: Long, dts: Long, streamId: Int = 0xE0): ByteArray =
        packet(pid, 0, pts).also {
            it[7] = streamId.toByte()
            it[11] = 0xC0.toByte()
            it[12] = 10
            it[18] = 0x10
            TsContinuity.writeTs(it, 18, dts)
        }

    /** Video hasta 903.000 con un PES cada 3.000: lo enviado termina en 906.000. */
    private fun sentUntil906000() = TsContinuity().apply {
        process(segment(packet(video, 0, 900_000), packet(video, 1, 903_000)), false)
    }

    @Test
    fun decodeAndPresentationTimesMoveTogether() {
        val out = sentUntil906000().process(segment(packetWithDts(video, pts = 7_000, dts = 1_000)), true)
        // Manda el de decodificación: es el primero que necesita la tele
        assertEquals(906_900L, TsContinuity.readTs(out, 18))
        assertEquals(912_900L, pts(out, 0))
    }

    @Test
    fun smallOverlapsAndGapsAreLeftAlone() {
        fun next(pts: Long) = pts(sentUntil906000().process(segment(packet(video, 0, pts)), false), 0)
        assertEquals("un segundo de superposición", 816_000L, next(816_000))
        assertEquals("más de un segundo es un salto", 906_900L, next(815_999))
        assertEquals("tres segundos de hueco", 1_176_000L, next(1_176_000))
        assertEquals("más de tres es un salto", 906_900L, next(1_176_001))
    }

    @Test
    fun continuesAfterTheTrackThatEndsLast() {
        val ts = TsContinuity()
        ts.process(
            segment(packet(video, 0, 900_000), packet(audio, 0, 900_000), packet(video, 1, 903_000), packet(audio, 1, 909_000)),
            false
        )
        // Y se acomoda con la pista que empieza primero, aunque venga segunda
        val out = ts.process(segment(packet(video, 0, 5_000), packet(audio, 0, 2_000)), true)
        assertEquals(918_900L, pts(out, 1))
        assertEquals(921_900L, pts(out, 0))
    }

    @Test
    fun aHoleIsNotTheLengthOfAFrame() {
        fun nextAfter(second: Long): Long {
            val ts = TsContinuity()
            ts.process(segment(packet(video, 0, 0), packet(video, 1, second)), false)
            return pts(ts.process(segment(packet(video, 0, 0)), true), 0)
        }
        assertEquals(89_999L * 2 + 900, nextAfter(89_999))
        assertEquals(90_000L + 900, nextAfter(90_000))
    }

    @Test
    fun packetsWithoutPayloadRepeatTheCounter() {
        fun adaptationOnly(cc: Int) = packet(video, cc).also { it[3] = (0x20 or cc).toByte(); it[4] = 183.toByte(); it[5] = 0 }
        val out = TsContinuity().process(
            segment(adaptationOnly(9), packet(video, 5), adaptationOnly(0), packet(video, 0), adaptationOnly(3)), false
        )
        assertEquals(listOf(9, 5, 5, 6, 6), (0..4).map { cc(out, it) })
        assertEquals("lo demás del encabezado no cambia", 0x20, out[2 * 188 + 3].toInt() and 0xF0)
    }

    @Test
    fun paddingAndNullPacketsAreNotTouched() {
        for (streamId in listOf(0xBE, 0xBF, 0xF0)) {
            val out = sentUntil906000().process(segment(packetWithDts(video, 7_000, 1_000, streamId)), true)
            assertEquals("tipo $streamId", 7_000L, pts(out, 0))
        }
        for (streamId in listOf(0xBD, 0xC0, 0xEF)) {
            val out = sentUntil906000().process(segment(packetWithDts(video, 7_000, 1_000, streamId)), true)
            assertEquals("tipo $streamId", 912_900L, pts(out, 0))
        }
        val nulls = TsContinuity().process(segment(packet(0x1FFF, 4), packet(0x1FFF, 4)), false)
        assertEquals(listOf(4, 4), (0..1).map { cc(nulls, it) })
    }
}
