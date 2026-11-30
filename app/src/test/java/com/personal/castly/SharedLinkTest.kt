package com.personal.castly

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedLinkTest {

    @Test
    fun plainUrl() = assertEquals("https://sololatino.net/pelicula/x", SharedLink.find("https://sololatino.net/pelicula/x"))

    @Test
    fun urlAfterTitle() =
        assertEquals("https://sitio.com/p?id=1&t=2", SharedLink.find("Padre de Familia\nhttps://sitio.com/p?id=1&t=2"))

    @Test
    fun trailingPunctuationIsDropped() =
        assertEquals("http://sitio.com/peli", SharedLink.find("Mirá esto (http://sitio.com/peli)."))

    @Test
    fun firstUrlWins() = assertEquals("https://a.com/1", SharedLink.find("https://a.com/1 y https://b.com/2"))

    @Test
    fun textWithoutUrl() = assertNull(SharedLink.find("una peli de terror"))

    @Test
    fun nothingShared() = assertNull(SharedLink.find(null))

    @Test
    fun sharedLocalVideoSupportsContentFileAndVideoExtensions() {
        assertTrue(SharedLink.isSupportedSharedVideo("content", "video/mp4", null))
        assertTrue(SharedLink.isSupportedSharedVideo("CONTENT", "video/x-matroska", "peli.mkv"))
        assertTrue(SharedLink.isSupportedSharedVideo("file", "application/octet-stream", "clip.mkv"))
        assertTrue(SharedLink.isSupportedSharedVideo("content", null, "VACACIONES.MP4"))

        assertFalse(SharedLink.isSupportedSharedVideo("https", "video/mp4", "stream.mp4"))
        assertFalse(SharedLink.isSupportedSharedVideo("http", "video/mp4", "stream.mp4"))
        assertFalse(SharedLink.isSupportedSharedVideo("content", "image/jpeg", "foto.jpg"))
        assertFalse(SharedLink.isSupportedSharedVideo("content", "text/plain", "nota.txt"))
        assertFalse(SharedLink.isSupportedSharedVideo("content", "application/octet-stream", "archivo.bin"))
        assertFalse(SharedLink.isSupportedSharedVideo(null, "video/mp4", "clip.mp4"))
    }
}
