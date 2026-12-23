package com.personal.castly.ui.tour

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TourTest {

    private val home = TourSeen()
    private val browser = TourSeen(browserOpen = true)
    private val video = browser.copy(videoFound = true)
    private val casting = video.copy(casting = true)

    @Test
    fun `avanza sola a medida que el usuario hace cada paso`() {
        var completed = 0
        val tour = TourState { completed++ }
        tour.start()
        tour.update(home)
        assertEquals(TourStep.WIFI, tour.step)
        tour.next()
        tour.update(home)
        assertEquals(TourStep.SEARCH, tour.step)
        assertEquals(0, completed)
        tour.update(browser)
        assertEquals(TourStep.PLAY, tour.step)
        assertEquals("al abrir el navegador ya no se repite en el próximo arranque", 1, completed)
        tour.update(video)
        assertEquals(TourStep.SEND, tour.step)
        tour.update(casting)
        assertEquals(TourStep.REMOTE, tour.step)
        tour.onBarTapped()
        tour.update(casting.copy(barTapped = tour.barTapped))
        assertEquals(TourStep.SOURCES, tour.step)
        tour.next()
        assertNull(tour.step)
    }

    @Test
    fun `vuelve atras si el video, el envio o el navegador ya no estan`() {
        assertEquals(TourStep.PLAY, tourAdvance(TourStep.SEND, browser))
        assertEquals(TourStep.SEARCH, tourAdvance(TourStep.PLAY, home))
        assertEquals(TourStep.PLAY, tourAdvance(TourStep.REMOTE, video))
        assertEquals(TourStep.SEARCH, tourAdvance(TourStep.REMOTE, home))
        assertEquals(TourStep.REMOTE, tourAdvance(TourStep.REMOTE, TourSeen(casting = true)))
    }

    @Test
    fun `saltar o salir termina y no vuelve a aparecer`() {
        var completed = false
        val tour = TourState { completed = true }
        tour.start()
        tour.next()
        tour.next()
        assertEquals(TourStep.SOURCES, tour.step)
        assertFalse(completed)
        tour.next()
        assertTrue(completed)
        assertNull(tour.step)
    }

    @Test
    fun `los toques se frenan en todos lados menos en el hueco`() {
        val screen = Size(100f, 200f)
        val hole = Rect(10f, 20f, 60f, 50f)
        val areas = blockedAreas(hole, screen)
        for (x in 1..99 step 7) for (y in 1..199 step 7) {
            val point = Offset(x.toFloat(), y.toFloat())
            assertEquals("$point", if (hole.contains(point)) 0 else 1, areas.count { it.contains(point) })
        }
        assertEquals(listOf(Rect(0f, 0f, 100f, 200f)), blockedAreas(null, screen))
        assertEquals(3, blockedAreas(Rect(-5f, 20f, 60f, 50f), screen).size)
        assertTrue(blockedAreas(hole, Size.Zero).isEmpty())
    }
}
