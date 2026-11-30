package com.personal.castly.data.repository

import org.junit.Assert.assertEquals
import org.junit.Test

class FavoritesUrlNormalizationTest {

    @Test
    fun trimsSingleAndRepeatedTrailingSlashes() {
        assertEquals("https://sitio.com", FavoritesRepository.normalizeUrl("https://sitio.com/"))
        assertEquals("https://sitio.com", FavoritesRepository.normalizeUrl("https://sitio.com///"))
    }

    @Test
    fun addsHttpsAndTrimsSpacesWhenSchemeMissing() {
        assertEquals("https://sitio.com", FavoritesRepository.normalizeUrl("  sitio.com/  "))
    }

    @Test
    fun preservesHttpSchemeAndSubpathWithoutTrailingSlash() {
        assertEquals("http://sitio.com/Pelis", FavoritesRepository.normalizeUrl("HTTP://Sitio.COM/Pelis/"))
    }

    @Test
    fun urlWithAndWithoutTrailingSlashProducesSameKey() {
        val withSlash = FavoritesRepository.normalizeUrl("https://sitio.com/series/")
        val withoutSlash = FavoritesRepository.normalizeUrl("https://sitio.com/series")
        assertEquals(withSlash, withoutSlash)
    }

    @Test
    fun schemeAndHostAreLowercasedWhilePreservingPathAndQueryCase() {
        assertEquals(
            FavoritesRepository.normalizeUrl("https://sitio.com/watch?v=AbC"),
            FavoritesRepository.normalizeUrl("https://SITIO.COM/watch?v=AbC")
        )
    }
}
