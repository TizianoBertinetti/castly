package com.personal.castly.core.stream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SegmentCacheTest {

    @Test
    fun `SegmentCache respeta el presupuesto de bytes y evicta los mas viejos`() {
        val cache = HlsStreamer.SegmentCache(capacity = 10, maxBytes = 1024L)
        val seg0 = ByteArray(600) { 1 }
        val seg1 = ByteArray(600) { 2 }
        val seg2 = ByteArray(500) { 3 }

        assertArrayEquals(seg0, cache.load("s0") { seg0 })
        assertEquals(1, cache.cachedCount())
        assertEquals(600L, cache.cachedBytes())

        // 600 + 600 = 1200 > 1024: debe evictar s0 y conservar s1
        assertArrayEquals(seg1, cache.load("s1") { seg1 })
        assertEquals(1, cache.cachedCount())
        assertEquals(600L, cache.cachedBytes())

        // 600 + 500 = 1100 > 1024: debe evictar s1 y conservar s2
        assertArrayEquals(seg2, cache.load("s2") { seg2 })
        assertEquals(1, cache.cachedCount())
        assertEquals(500L, cache.cachedBytes())

        // Si entra dentro del presupuesto junto con s2 (500 + 400 = 900 <= 1024), ambos permanecen
        val seg3 = ByteArray(400) { 4 }
        assertArrayEquals(seg3, cache.load("s3") { seg3 })
        assertEquals(2, cache.cachedCount())
        assertEquals(900L, cache.cachedBytes())

        // Un hit no vuelve a llamar al loader
        var reloaded = false
        assertArrayEquals(seg2, cache.load("s2") { reloaded = true; seg2 })
        assertTrue(!reloaded)

        cache.clear()
        assertEquals(0, cache.cachedCount())
        assertEquals(0L, cache.cachedBytes())
    }

    @Test
    fun `SegmentCache no contabiliza descargas fallidas ni mayores al presupuesto unico`() {
        val cache = HlsStreamer.SegmentCache(capacity = 5, maxBytes = 1024L)
        assertNull(cache.load("bad") { null })
        assertEquals(0, cache.cachedCount())
        assertEquals(0L, cache.cachedBytes())

        try {
            cache.load("err") { throw IOException("timeout") }
        } catch (_: IOException) {
            // esperado
        }
        assertEquals(0, cache.cachedCount())
        assertEquals(0L, cache.cachedBytes())

        // Un segmento aislado mayor a maxBytes se conserva temporalmente hasta que llegue otro
        val huge = ByteArray(2048) { 9 }
        assertArrayEquals(huge, cache.load("huge") { huge })
        assertEquals(1, cache.cachedCount())
        assertEquals(2048L, cache.cachedBytes())

        val small = ByteArray(200) { 5 }
        assertArrayEquals(small, cache.load("small") { small })
        assertEquals(1, cache.cachedCount())
        assertEquals(200L, cache.cachedBytes())
    }
}
