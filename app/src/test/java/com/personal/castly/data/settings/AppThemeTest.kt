package com.personal.castly.data.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AppThemeTest {

    @Test
    fun storedNamesRoundTrip() {
        AppTheme.choices.forEach { assertEquals(it, AppTheme.fromStored(it.name)) }
    }

    @Test
    fun unknownOrMissingFallsBackToTheDefault() {
        assertEquals(AppTheme.DEFAULT, AppTheme.fromStored(null))
        assertEquals(AppTheme.DEFAULT, AppTheme.fromStored(""))
        assertEquals(AppTheme.DEFAULT, AppTheme.fromStored("sepia"))
    }

    @Test
    fun colonIsNotOffered() {
        assertEquals(AppTheme.LIGHT, AppTheme.DEFAULT)
        assertFalse(AppTheme.COLON in AppTheme.choices)
        assertEquals(AppTheme.LIGHT, AppTheme.fromStored("COLON"))
    }

    @Test
    fun displayNamesAreTheOnesInSettings() {
        assertEquals(listOf("Colón de Santa Fe", "Claro", "Oscuro"), AppTheme.entries.map { it.displayName })
    }
}