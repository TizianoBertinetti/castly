package com.personal.castly.ui.browser

import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserTabManagerTest {

    private fun fakeManager(): BrowserTabManager {
        var seq = 0
        return BrowserTabManager { "tab-${++seq}" }
    }

    @Test
    fun ensureInitialTabEsIdempotenteYRespetaTopeMaximo() {
        val manager = fakeManager()
        val first = manager.ensureInitialTab("https://uno.example/")
        val again = manager.ensureInitialTab("https://otro.example/")
        assertEquals(first.id, again.id)
        assertEquals("https://uno.example/", again.url)

        for (i in 2..BrowserTabManager.MAX_TABS) {
            val opened = manager.openTab("https://sitio$i.example/")
            assertEquals("tab-$i", opened?.id)
        }
        assertEquals(BrowserTabManager.MAX_TABS, manager.count())
        assertNull(manager.openTab("https://exceso.example/"))
        assertEquals("tab-${BrowserTabManager.MAX_TABS}", manager.activeId)
    }

    @Test
    fun cambiarPestanaAislaCatalogoDeVideosYModoEscritorio() {
        val manager = fakeManager()
        val t1 = manager.ensureInitialTab("https://pelis.example/")
        t1.catalog.onDetected(VideoUrl("https://cdn.example/1.m3u8", StreamType.HLS), 100L)

        val t2 = manager.openTab("https://deportes.example/", desktopMode = true)!!
        t2.catalog.onDetected(VideoUrl("https://cdn.example/2a.m3u8", StreamType.HLS), 200L)
        t2.catalog.onDetected(VideoUrl("https://cdn.example/2b.mp4", StreamType.MP4), 210L)

        assertEquals(t2.id, manager.activeId)
        assertEquals(2, manager.activeTabOrNull()?.catalog?.videos?.size)
        assertTrue(manager.activeTabOrNull()?.desktopMode == true)

        assertTrue(manager.selectTab(t1.id))
        assertEquals(1, manager.activeTabOrNull()?.catalog?.videos?.size)
        assertEquals("https://cdn.example/1.m3u8", manager.activeTabOrNull()?.catalog?.active?.url)
        assertFalse(manager.activeTabOrNull()?.desktopMode == true)

        assertEquals(true, manager.toggleDesktopMode(t1.id))
        val summaries = manager.summaries()
        assertEquals(2, summaries.size)
        assertTrue(summaries[0].isActive && summaries[0].desktopMode && summaries[0].videoCount == 1)
        assertTrue(!summaries[1].isActive && summaries[1].desktopMode && summaries[1].videoCount == 2)
    }

    @Test
    fun cerrarPestanaActivaPasaALaVecinaYCerrarUltimaAvisaSalida() {
        val manager = fakeManager()
        val t1 = manager.ensureInitialTab("https://1.example/")
        val t2 = manager.openTab("https://2.example/")!!
        val t3 = manager.openTab("https://3.example/")!!

        assertTrue(manager.selectTab(t2.id))
        val afterCloseMid = manager.closeTab(t2.id)
        assertEquals(TabCloseOutcome.Switched(t2.id, t3.id), afterCloseMid)
        assertEquals(t3.id, manager.activeId)

        val afterCloseEnd = manager.closeTab(t3.id)
        assertEquals(TabCloseOutcome.Switched(t3.id, t1.id), afterCloseEnd)
        assertEquals(t1.id, manager.activeId)

        val afterCloseLast = manager.closeTab(t1.id)
        assertEquals(TabCloseOutcome.ClosedLast(t1.id), afterCloseLast)
        assertEquals(0, manager.count())
        assertEquals(TabCloseOutcome.NotFound, manager.closeTab("inexistente"))
    }

    @Test
    fun pickTabHoldersToEvict_mantieneActivaYDesalojaMasAntiguas() {
        assertTrue(pickTabHoldersToEvict(mapOf("a" to 1L, "b" to 2L, "c" to 3L), activeTabId = "c", maxLive = 3).isEmpty())

        val usage = mapOf(
            "t1" to 100L, // activa aunque tenga timestamp antiguo: nunca se desaloja
            "t2" to 200L, // víctima más vieja entre inactivas
            "t3" to 300L, // segunda víctima más vieja
            "t4" to 400L,
            "t5" to 500L
        )
        val victims = pickTabHoldersToEvict(usage, activeTabId = "t1", maxLive = 3)
        assertEquals(listOf("t2", "t3"), victims)
    }
}
