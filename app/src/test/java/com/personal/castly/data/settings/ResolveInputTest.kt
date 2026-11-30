package com.personal.castly.data.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** AppSettings.resolveInput sin init(): usa el buscador por defecto (Google). */
class ResolveInputTest {

    @Test
    fun emptyInputIsIgnored() {
        assertNull(AppSettings.resolveInput(""))
        assertNull(AppSettings.resolveInput("   "))
    }

    @Test
    fun fullUrlsAreKeptAsIs() {
        assertEquals("https://videos.example/peli?id=1", AppSettings.resolveInput("  https://videos.example/peli?id=1 "))
        assertEquals("HTTP://example.com", AppSettings.resolveInput("HTTP://example.com"))
    }

    @Test
    fun bareDomainsGetHttps() {
        assertEquals("https://example.com", AppSettings.resolveInput("example.com"))
        assertEquals("https://videos.example.org/en-vivo", AppSettings.resolveInput("videos.example.org/en-vivo"))
    }

    @Test
    fun anythingElseIsSearched() {
        assertEquals("https://www.google.com/search?q=colon+vs+union", AppSettings.resolveInput("colon vs union"))
        // Con espacio no es un dominio aunque tenga punto
        assertEquals("https://www.google.com/search?q=ver+river+vs+boca+en+vivo.", AppSettings.resolveInput("ver river vs boca en vivo."))
        assertEquals("https://www.google.com/search?q=f%C3%BAtbol+%26+m%C3%A1s", AppSettings.resolveInput("fútbol & más"))
    }

    @Test
    fun eachEngineBuildsItsSearchUrl() {
        assertEquals("https://duckduckgo.com/?q=a%2Bb", SearchEngine.DUCKDUCKGO.searchUrl("a+b"))
        assertEquals("https://www.bing.com/search?q=hola+mundo", SearchEngine.BING.searchUrl("hola mundo"))
    }
}
