package com.personal.castly.data.favicons

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FaviconStoreTest {

    @Test
    fun `hostKey normaliza esquema www y subdominio m`() {
        val a = FaviconStore.hostKey("https://www.EjemploVideo.com/ver/123?t=1")
        val b = FaviconStore.hostKey("http://m.ejemplovideo.com/otro")
        val c = FaviconStore.hostKey("ejemplovideo.com")
        val other = FaviconStore.hostKey("https://otro-sitio.com")

        assertEquals(a, b)
        assertEquals(b, c)
        assertNotEquals(a, other)
        assertNull(FaviconStore.hostKey(""))
        assertNull(FaviconStore.hostKey("sin-dominio"))
    }

    @Test
    fun `extractIconUrlFromHtml prioriza apple-touch-icon sobre icon y resuelve rutas relativas`() {
        val html = """
            <html><head>
              <link rel="shortcut icon" href="/legacy.ico">
              <link rel="icon" type="image/png" href="/assets/icon-32.png">
              <link rel="apple-touch-icon" sizes="180x180" href="/apple-touch-icon.png?v=2">
            </head></html>
        """.trimIndent()

        assertEquals(
            "https://sitio.example/apple-touch-icon.png?v=2",
            FaviconStore.extractIconUrlFromHtml(html, "https://sitio.example/ver/1")
        )
    }

    @Test
    fun `extractIconUrlFromHtml soporta orden inverso de atributos comillas simples y descarta svg o javascript`() {
        val html = """
            <html><head>
              <link href='/logo.svg' rel='apple-touch-icon'>
              <link href='javascript:alert(1)' rel='icon'>
              <link href='//cdn.sitio.example/img/fav.png' rel='icon'>
            </head></html>
        """.trimIndent()

        assertEquals(
            "https://cdn.sitio.example/img/fav.png",
            FaviconStore.extractIconUrlFromHtml(html, "https://sitio.example/")
        )
    }

    @Test
    fun `pruneDiskCache elimina png mas antiguos y temporales sobrantes`() {
        val dir = Files.createTempDirectory("castly-favicons-test").toFile()
        try {
            val baseTime = 1_700_000_000_000L
            for (i in 1..6) {
                File(dir, "site$i.png").apply {
                    writeBytes(byteArrayOf(1, 2, 3))
                    setLastModified(baseTime + i * 10_000L)
                }
            }
            val orphanTmp = File(dir, "unfinished.png.tmp").apply { writeBytes(byteArrayOf(9)) }

            val removed = FaviconStore.pruneDiskCache(dir, maxFiles = 3)

            assertEquals(3, removed)
            assertFalse(orphanTmp.exists())
            assertFalse(File(dir, "site1.png").exists())
            assertFalse(File(dir, "site2.png").exists())
            assertFalse(File(dir, "site3.png").exists())
            assertTrue(File(dir, "site4.png").exists())
            assertTrue(File(dir, "site5.png").exists())
            assertTrue(File(dir, "site6.png").exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
