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

    @Test
    fun parseHttpByteRangeAndLocalExtensionWorkForAllEdgeCases() {
        assertEquals(MediaStreamServer.ByteRangeResult.None, MediaStreamServer.parseHttpByteRange(null, 100L))
        assertEquals(
            MediaStreamServer.ByteRangeResult.Valid(10L, 29L),
            MediaStreamServer.parseHttpByteRange("bytes=10-29", 100L)
        )
        assertEquals(
            MediaStreamServer.ByteRangeResult.Valid(50L, 99L),
            MediaStreamServer.parseHttpByteRange("bytes=50-", 100L)
        )
        assertEquals(
            MediaStreamServer.ByteRangeResult.Valid(90L, 99L),
            MediaStreamServer.parseHttpByteRange("bytes=-10", 100L)
        )
        assertEquals(
            MediaStreamServer.ByteRangeResult.Valid(0L, 99L),
            MediaStreamServer.parseHttpByteRange("bytes=-500", 100L)
        )
        assertEquals(
            MediaStreamServer.ByteRangeResult.Unsatisfiable,
            MediaStreamServer.parseHttpByteRange("bytes=100-", 100L)
        )
        assertEquals(
            MediaStreamServer.ByteRangeResult.Unsatisfiable,
            MediaStreamServer.parseHttpByteRange("bytes=30-10", 100L)
        )
        assertEquals("mkv", LocalMediaReader.fileExtensionForMime("video/x-matroska", "clip.bin"))
        assertEquals("webm", LocalMediaReader.fileExtensionForMime(null, "clip.WEBM"))
        assertEquals("mp4", LocalMediaReader.fileExtensionForMime("application/octet-stream", "sin_ext"))

        val localSession = MediaStreamServer.Session("loc99", MediaStreamServer.Kind.LOCAL_FILE, "content://v/1", emptyMap(), contentType = "video/x-matroska")
        assertTrue(MediaStreamServer.urlFor(localSession).endsWith("/loc99/video.mkv"))
        assertFalse(localSession.isHls)
    }
}
