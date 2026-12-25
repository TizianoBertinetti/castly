package com.personal.castly.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneAudioDriftTest {

    @Test
    fun `clampOffset acota dentro del rango valido`() {
        assertEquals(PhoneAudioDrift.MIN_OFFSET_MS, PhoneAudioDrift.clampOffset(-9_000L))
        assertEquals(PhoneAudioDrift.MAX_OFFSET_MS, PhoneAudioDrift.clampOffset(9_000L))
        assertEquals(-300L, PhoneAudioDrift.clampOffset(-300L))
    }

    @Test
    fun `computeTargetPositionMs proyecta posicion con offset y respeta limites`() {
        assertEquals(
            10_700L,
            PhoneAudioDrift.computeTargetPositionMs(
                tvPositionMs = 10_000L,
                durationMs = 60_000L,
                offsetMs = 200L,
                elapsedSincePollMs = 500L,
                tvPlaying = true
            )
        )
        // En pausa no extrapola tiempo transcurrido
        assertEquals(
            9_500L,
            PhoneAudioDrift.computeTargetPositionMs(
                tvPositionMs = 10_000L,
                durationMs = 60_000L,
                offsetMs = -500L,
                elapsedSincePollMs = 800L,
                tvPlaying = false
            )
        )
        // Nunca negativo ni mayor a la duración
        assertEquals(0L, PhoneAudioDrift.computeTargetPositionMs(100L, 60_000L, -500L))
        assertEquals(60_000L, PhoneAudioDrift.computeTargetPositionMs(59_800L, 60_000L, 500L))
    }

    @Test
    fun `shouldResync corrige saltos grandes al instante y derivas chicas tras el cooldown`() {
        assertFalse(PhoneAudioDrift.shouldResync(10_000L, 10_300L, canSeek = true, msSinceLastResync = 2_000L))
        assertTrue(PhoneAudioDrift.shouldResync(10_000L, 10_600L, canSeek = true, msSinceLastResync = 2_000L))
        // Deriva chica dentro del cooldown no resincroniza
        assertFalse(PhoneAudioDrift.shouldResync(10_000L, 10_800L, canSeek = true, msSinceLastResync = 500L))
        // Salto grande (ej. adelantar con la barra o +10s) resincroniza de inmediato sin esperar cooldown
        assertTrue(PhoneAudioDrift.shouldResync(10_000L, 20_000L, canSeek = true, msSinceLastResync = 200L))
        assertFalse(PhoneAudioDrift.shouldResync(10_000L, 12_000L, canSeek = false, msSinceLastResync = 5_000L))
    }

    @Test
    fun `formatOffset formatea milisegundos y segundos legibles`() {
        assertEquals("0 ms", PhoneAudioDrift.formatOffset(0L))
        assertEquals("+200 ms", PhoneAudioDrift.formatOffset(200L))
        assertEquals("-500 ms", PhoneAudioDrift.formatOffset(-500L))
        assertEquals("+1 s", PhoneAudioDrift.formatOffset(1_000L))
        assertEquals("-1.5 s", PhoneAudioDrift.formatOffset(-1_500L))
    }

    @Test
    fun `la posicion se proyecta hasta 10 s desde la ultima consulta`() {
        fun at(elapsed: Long) = PhoneAudioDrift.computeTargetPositionMs(10_000L, 60_000L, 0L, elapsed, tvPlaying = true)
        assertEquals(15_000L, at(5_000L))
        assertEquals(20_000L, at(30_000L))
    }
}
