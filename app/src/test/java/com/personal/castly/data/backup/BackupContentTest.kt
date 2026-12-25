package com.personal.castly.data.backup

import com.personal.castly.data.db.FavoriteCategory
import com.personal.castly.data.iptv.IptvStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BackupContentTest {

    private fun zip(vararg files: Pair<String, String>) = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { z -> files.forEach { (n, t) -> z.putNextEntry(ZipEntry(n)); z.write(t.toByteArray()); z.closeEntry() } }
    }.toByteArray()

    private fun read(bytes: ByteArray) = BackupContent.readFrom(ByteArrayInputStream(bytes))

    @Test
    fun `lo que se guarda vuelve igual`() {
        val content = BackupContent(
            sites = listOf(BackupContent.Site("Mi\tsitio ñ", "https://a.com/x", FavoriteCategory.SERIES)),
            history = "1\tVideo", series = "a.com|dark\t0",
            playlists = listOf(IptvStore.Saved("Aire", "https://a.com/l.m3u", "#EXTM3U\n"), IptvStore.Saved("Local", null, "#EXTM3U\nb")),
            channels = listOf("https://a.com/canal")
        )
        val out = ByteArrayOutputStream()
        content.writeTo(out)
        assertEquals(content, read(out.toByteArray()))
    }

    @Test
    fun `rechaza lo que no es una copia`() {
        listOf("cualquier cosa".toByteArray(), ByteArray(0), zip("otro.txt" to "1"), zip(*Array(40) { "$it" to "" })).forEach {
            assertEquals(BackupContent.NOT_A_BACKUP, assertThrows(IOException::class.java) { read(it) }.message)
        }
        assertThrows(IOException::class.java) { read(zip("castly.txt" to "99")) }
        // Un ZIP chico que se infla más que el tope
        assertThrows(IOException::class.java) { read(zip("castly.txt" to "1", "historial.tsv" to "a".repeat(9 * 1024 * 1024))) }
    }

    @Test
    fun `con otro ZIP corta en el primer archivo ajeno y tolera carpetas`() {
        assertThrows(IOException::class.java) { read(zip("castly.txt" to "1", "foto.jpg" to "x")) }
        assertEquals(0, read(zip("listas/" to "", "castly.txt" to "1")).playlists.size)
    }

    @Test
    fun `ignora direcciones que no son de la web y categorias desconocidas`() {
        val content = read(zip(
            "castly.txt" to "1",
            "sitios.tsv" to "Malo\tfile:///data/x\tSERIES\nBueno\thttps://b.com\tRARA\nsuelto",
            "canales_favoritos.txt" to "javascript:x\nhttps://c.com/1"
        ))
        assertEquals(listOf(BackupContent.Site("Bueno", "https://b.com", FavoriteCategory.OTROS)), content.sites)
        assertEquals(listOf("https://c.com/1"), content.channels)
    }
}
