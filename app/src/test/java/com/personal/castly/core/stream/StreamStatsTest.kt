package com.personal.castly.core.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StreamStatsTest {

    private var now = 1_000L
    private val stats = StreamStats { now }

    @Test
    fun connectionMeasuresFirstByteAndDuration() {
        val c = stats.connect("GET", "bytes=0-", "TV/1.0")
        now += 250
        c.sent(1_000, 5_000_000)
        now += 750
        c.finish("cerrada por el TV")
        c.finish("otra vez") // solo cuenta la primera

        assertEquals(1, c.number)
        assertEquals(250L, c.firstByteMs)
        assertEquals(1_000L, c.durationMs)
        assertEquals("cerrada por el TV", c.end)
        assertEquals(1_000L, c.bytes)
        assertEquals(5L, c.sendingMs)
        assertEquals(1_000L, stats.totalBytesSent)
    }

    @Test
    fun firstMegabyteTimeIsRecordedOnce() {
        val c = stats.connect("GET", null, null)
        assertEquals(-1L, c.firstMegabyteSendingMs)
        c.sent(600_000, 10_000_000)
        c.sent(600_000, 20_000_000)
        c.sent(600_000, 70_000_000)
        assertEquals(30L, c.firstMegabyteSendingMs)
    }

    @Test
    fun segmentsGiveSourceSpeed() {
        assertNull(stats.sourceKbps)
        now += 400
        stats.segmentLoaded(125_000, 500)
        stats.segmentLoaded(125_000, 1_500)

        assertEquals(400L, stats.firstSegmentMs)
        assertEquals(2, stats.segmentsLoaded)
        assertEquals(1_500L, stats.slowestSegmentMs)
        assertEquals(1_000L, stats.sourceKbps) // 250 KB en 2 s
    }

    @Test
    fun droppedSegmentsAndEndOfSourceAreLosses() {
        stats.sourceError("reintento")
        assertNull(stats.lastLoss)

        now += 10
        stats.segmentDropped(42, 3)
        assertEquals(1, stats.segmentsDropped)
        assertEquals(10L to "Segmento 42 perdido tras 3 intentos", stats.lastLoss)

        now += 10
        stats.sourceEnded("la página dejó de responder")
        assertEquals(20L to "la página dejó de responder", stats.sourceEnded)
        assertEquals(3, stats.totalSourceErrors)
    }

    @Test
    fun listsAreCappedButTotalsKeepCounting() {
        repeat(50) { stats.connect("GET", null, null) }
        repeat(20) { stats.sourceError("error $it") }

        assertEquals(50, stats.totalConnections)
        assertEquals(30, stats.connections.size)
        assertEquals(20, stats.totalSourceErrors)
        assertEquals(12, stats.sourceErrors.size)
    }
}
