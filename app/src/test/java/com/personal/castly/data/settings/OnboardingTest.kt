package com.personal.castly.data.settings

import com.personal.castly.core.update.MemoryContext
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingTest {

    @Test
    fun `onboarding arranca en false y se puede marcar como completado`() {
        // Sin nada guardado: un usuario nuevo tiene que ver el recorrido
        AppSettings.init(MemoryContext())
        assertFalse(AppSettings.onboardingCompleted.value)
        AppSettings.setOnboardingCompleted(true)
        assertTrue(AppSettings.onboardingCompleted.value)
    }
}
