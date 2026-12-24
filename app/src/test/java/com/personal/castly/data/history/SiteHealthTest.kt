package com.personal.castly.data.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SiteHealthTest {

    @get:Rule val folder = TemporaryFolder()
    private lateinit var file: File

    @Before
    fun setUp() {
        file = File(folder.root, "sitios.txt")
        SiteHealth.init(file)
        SiteHealth.flushForTest()
    }

    @Test
    fun `avisa a la tercera falla seguida de un sitio que andaba`() {
        SiteHealth.record("https://www.ejemplo.com/a", worked = true)
        assertFalse(SiteHealth.record("https://ejemplo.com/b", worked = false)!!.broken)
        assertFalse(SiteHealth.record("https://ejemplo.com/c", worked = false)!!.broken)
        assertTrue(SiteHealth.record("https://ejemplo.com/d", worked = false)!!.broken)
    }

    @Test
    fun `un envio bueno borra las fallas`() {
        SiteHealth.record("https://ejemplo.com/a", worked = true)
        repeat(5) { SiteHealth.record("https://ejemplo.com/b", worked = false) }
        val site = SiteHealth.record("https://ejemplo.com/c", worked = true)!!
        assertEquals(0, site.failsInARow)
        assertEquals(2, site.worked)
    }

    @Test
    fun `un sitio que nunca anduvo no dejo de andar`() {
        repeat(5) { SiteHealth.record("https://nuevo.com/", worked = false) }
        assertTrue(SiteHealth.mostUsed(8).isEmpty())
        assertFalse(SiteHealth.record("https://nuevo.com/", worked = false)!!.broken)
    }

    @Test
    fun `los archivos y canales no son sitios`() {
        assertNull(SiteHealth.record(null, worked = true))
        assertNull(SiteHealth.record("content://media/1", worked = true))
    }

    @Test
    fun `los que fallan van primero y todo se guarda`() {
        repeat(3) { SiteHealth.record("https://anda.com/", worked = true) }
        SiteHealth.record("https://roto.com/", worked = true, nowMs = 7L)
        repeat(3) { SiteHealth.record("https://roto.com/", worked = false) }
        SiteHealth.flushForTest()
        SiteHealth.init(file)
        SiteHealth.flushForTest()
        assertEquals(listOf("roto.com", "anda.com"), SiteHealth.mostUsed(8).map { it.host })
        assertEquals(7L, SiteHealth.mostUsed(8).first().lastWorkedMs)
    }
}
