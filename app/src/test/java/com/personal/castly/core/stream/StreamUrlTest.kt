package com.personal.castly.core.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** La URL del video que se le pasa al TV. */
class StreamUrlTest {

    /** El Philips 43PFG5102 recién prendido nunca iba a buscar una URL con "&": quedaba cargando hasta desenchufarlo. */
    @Test
    fun tvUrlHasNoAmpersand() {
        val session = MediaStreamServer.Session("ab12cd34", MediaStreamServer.Kind.HLS_TS, "https://cdn.example.com/index.m3u8", emptyMap())
        val url = MediaStreamServer.urlFor(session)
        assertFalse(url, '&' in url)
        assertTrue(url, url.endsWith("/ab12cd34/stream.ts"))
    }

    @Test
    fun sessionIdComesFromThePath() {
        assertEquals("ab12cd34", MediaStreamServer.sessionIdOf("/ab12cd34/stream.ts"))
        assertNull(MediaStreamServer.sessionIdOf("/stream.ts"))
        assertNull(MediaStreamServer.sessionIdOf("/a/b/stream.ts"))
    }
}
