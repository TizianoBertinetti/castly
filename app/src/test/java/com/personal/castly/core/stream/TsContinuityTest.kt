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
}
