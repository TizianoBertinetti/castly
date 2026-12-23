package com.personal.castly.core.stream

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Otra app puede mandar cualquier ruta por «Abrir con»: los datos de Castly no pueden salir hacia la tele. */
class LocalMediaInsideTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `los archivos propios quedan afuera, tambien con puntos`() {
        val own = tmp.newFolder("com.castly")
        val cookies = File(own, "Cookies").apply { writeText("x") }
        val movies = tmp.newFolder("Movies")
        assertTrue(LocalMediaReader.isInside(cookies, listOf(own)))
        assertTrue(LocalMediaReader.isInside(File(movies, "../com.castly/Cookies"), listOf(own)))
    }

    @Test
    fun `un video comun se puede mandar`() {
        val own = tmp.newFolder("com.castly")
        // Mismo comienzo de nombre, otra carpeta
        val video = tmp.newFolder("com.castly.videos").resolve("peli.mp4").apply { writeText("x") }
        assertFalse(LocalMediaReader.isInside(video, listOf(own)))
    }
}
