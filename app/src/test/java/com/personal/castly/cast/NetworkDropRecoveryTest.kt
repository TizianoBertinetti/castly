package com.personal.castly.cast

import com.personal.castly.cast.NetworkDropRecovery.Decision
import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkDropRecoveryTest {

    @Test
    fun oneDropClosesSeveralConnectionsButResumesOnce() {
        val recovery = NetworkDropRecovery(minIntervalMs = 20_000)
        assertEquals(Decision.RESUME, recovery.onDrop(1_000))
        assertEquals("el HEAD y el GET del mismo corte", Decision.SAME_DROP, recovery.onDrop(1_050))
        assertEquals(1, recovery.resumes)
    }

    @Test
    fun aLaterDropResumesAgain() {
        val recovery = NetworkDropRecovery(minIntervalMs = 20_000)
        recovery.onDrop(0)
        assertEquals(Decision.RESUME, recovery.onDrop(60_000))
    }

    @Test
    fun aNetworkThatKeepsDroppingEventuallyGivesUp() {
        val recovery = NetworkDropRecovery(minIntervalMs = 1_000, maxPerCast = 3)
        repeat(3) { assertEquals(Decision.RESUME, recovery.onDrop(it * 10_000L)) }
        assertEquals(Decision.GIVE_UP, recovery.onDrop(100_000))
    }

    @Test
    fun eachCastStartsFresh() {
        val recovery = NetworkDropRecovery(minIntervalMs = 20_000, maxPerCast = 1)
        recovery.onDrop(0)
        recovery.reset()
        assertEquals(Decision.RESUME, recovery.onDrop(1_000))
    }
}
