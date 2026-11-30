package com.personal.castly

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
