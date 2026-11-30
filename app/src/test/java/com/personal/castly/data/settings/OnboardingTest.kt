package com.personal.castly.data.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingTest {

    @Test
    fun `onboarding arranca en false y se puede marcar como completado`() {
        AppSettings.setOnboardingCompleted(false)
        assertFalse(AppSettings.onboardingCompleted.value)
        AppSettings.setOnboardingCompleted(true)
        assertTrue(AppSettings.onboardingCompleted.value)
    }
}
