package com.personal.castly.ui

import com.personal.castly.cast.LanNetwork
import com.personal.castly.ui.cast.NoTvHelp
import com.personal.castly.ui.home.Splashes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import kotlin.random.Random

class HomeAndHelpTest {

    @Test
    fun `un día común sale uno de la lista y tocarlo lo cambia`() {
        val day = LocalDate.of(2027, 7, 14)
        val random = Random(42)
        val first = Splashes.pick(day, random)
        assertTrue(first in Splashes.messages)
        repeat(20) { assertNotEquals(first, Splashes.next(first, day, random)) }
    }

    @Test
    fun `sin Wi-Fi se dice eso y no lo de siempre`() {
        val advice = NoTvHelp.advise(LanNetwork.Status(onWifi = false, vpnActive = false, ipv4 = null), emptyList())
        assertTrue(advice.title, "Wi-Fi" in advice.title)
    }

    @Test
    fun `la última tele en otra red se nota`() {
        val advice = NoTvHelp.advise(LanNetwork.Status(onWifi = true, vpnActive = true, ipv4 = "192.168.1.40"), listOf("192.168.0.21"))
        assertTrue(advice.tips.any { "VPN" in it })
        assertTrue(advice.tips.joinToString(), advice.tips.any { "192.168.0.x" in it && "192.168.1.x" in it })
        assertEquals("10.0.0", NoTvHelp.subnet("10.0.0.7"))
        assertEquals(null, NoTvHelp.subnet("tele.local"))
    }
}
