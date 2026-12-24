package com.personal.castly.cast

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LastTvTest {

    private var now = 0L

    init {
        LastTv.clock = { now }
    }

    @After
    fun tearDown() {
        LastTv.forget()
    }

    @Test
    fun `la TV elegida vale 30 minutos y después se olvida`() {
        LastTv.use("http://192.168.0.21:1400/desc.xml", "Philips")
        now += LastTv.TTL_MS - 1
        assertEquals("Philips", LastTv.current()?.name)
        now += 2
        assertNull(LastTv.current())
        assertNull(LastTv.chosen.value)
    }

    @Test
    fun `mientras se mira algo no vence`() {
        LastTv.use("http://192.168.0.21:1400/desc.xml", "Philips")
        repeat(10) {
            now += LastTv.TTL_MS / 2
            LastTv.touch()
        }
        assertEquals("Philips", LastTv.current()?.name)
    }

    @Test
    fun `cerrar la app la olvida`() {
        LastTv.use("http://192.168.0.21:1400/desc.xml", "Philips")
        LastTv.forget()
        assertNull(LastTv.current())
    }
}
