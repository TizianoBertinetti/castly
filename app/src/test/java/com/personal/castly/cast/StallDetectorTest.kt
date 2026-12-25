package com.personal.castly.cast

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StallDetectorTest {

    /** Simula el polling de a 1 s: [positions] es la posición que reporta el TV en cada consulta. */
    private fun run(detector: StallDetector, positions: List<Long?>, state: String = "PLAYING", start: Long = 0): List<Int> =
        positions.mapIndexedNotNull { i, pos -> i.takeIf { detector.update(start + i * 1000L, state, pos) } }

    private fun playing(fromSec: Int, seconds: Int) = (fromSec until fromSec + seconds).map { it * 1000L }
    private fun stuck(atSec: Int, seconds: Int) = List(seconds) { atSec * 1000L }

    @Test
    fun `dos trabas seguidas bajan la calidad`() {
        val d = StallDetector()
        val acts = run(d, playing(0, 20) + stuck(20, 7) + playing(20, 30) + stuck(50, 7))
        assertTrue("debería actuar en la segunda traba: $acts", acts.size == 1 && acts.single() > 57)
    }

    @Test
    fun `una traba corta sola no hace nada, una larga sí`() {
        assertTrue(run(StallDetector(), playing(0, 20) + stuck(20, 8) + playing(20, 20)).isEmpty())
        assertTrue(run(StallDetector(), playing(0, 20) + stuck(20, 20)).isNotEmpty())
    }

    @Test
    fun `la carga inicial y la pausa no cuentan como trabas`() {
        // Cargando: posición en 0 un rato largo antes de arrancar
        assertTrue(run(StallDetector(), stuck(0, 30) + playing(0, 10)).isEmpty())
        // En pausa la posición no avanza y está bien
        val d = StallDetector()
        assertTrue(run(d, playing(0, 10)).isEmpty())
        assertFalse((10..60).any { d.update(it * 1000L, "PAUSED_PLAYBACK", 9_000) })
    }

    @Test
    fun `trabas separadas por mucho tiempo no se suman`() {
        val d = StallDetector()
        val acts = run(d, playing(0, 10) + stuck(10, 7) + playing(10, 240) + stuck(250, 7))
        assertTrue(acts.toString(), acts.isEmpty())
    }

    @Test
    fun `retroceder con el control de la tele no es una traba`() {
        assertTrue(run(StallDetector(), playing(0, 60) + playing(5, 40)).isEmpty())
    }
}
