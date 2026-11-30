package com.personal.castly.data.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UiScaleTest {

    @Test
    fun storedNamesRoundTrip() {
        UiScale.entries.forEach { assertEquals(it, UiScale.fromStored(it.name)) }
    }

    @Test
    fun unknownOrMissingFallsBackToMedium() {
        assertEquals(UiScale.MEDIUM, UiScale.DEFAULT)
        assertEquals(UiScale.MEDIUM, UiScale.fromStored(null))
        assertEquals(UiScale.MEDIUM, UiScale.fromStored(""))
        assertEquals(UiScale.MEDIUM, UiScale.fromStored("huge"))
    }

    @Test
    fun displayNamesAndScaleFactorsAreMonotonicAndSafe() {
        assertEquals(listOf("Pequeño", "Mediano", "Grande"), UiScale.entries.map { it.displayName })
        assertEquals(1.0f, UiScale.MEDIUM.scaleFactor, 0.0001f)
        assertTrue(UiScale.SMALL.scaleFactor < UiScale.MEDIUM.scaleFactor)
        assertTrue(UiScale.MEDIUM.scaleFactor < UiScale.LARGE.scaleFactor)
        UiScale.entries.forEach { scale ->
            assertTrue("Factor fuera de rango seguro: $scale", scale.scaleFactor in 0.8f..1.25f)
        }
    }
}
