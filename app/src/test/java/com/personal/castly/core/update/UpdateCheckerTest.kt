package com.personal.castly.core.update

import com.personal.castly.data.settings.AppSettings
import com.personal.castly.data.settings.MemoryContext
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {

    @Test
    fun `compara versiones por numero y no por texto`() {
        assertTrue(UpdateChecker.isNewer("v1.0.1", "1.0.0"))
        assertTrue(UpdateChecker.isNewer("v1.10.0", "1.9.3"))
        assertTrue(UpdateChecker.isNewer("2.0", "1.9.9"))
        assertFalse(UpdateChecker.isNewer("v1.0.0", "1.0.0"))
        assertFalse(UpdateChecker.isNewer("v1.0.0", "1.0.0-debug"))
        assertFalse(UpdateChecker.isNewer("v0.9.0", "1.0.0"))
        assertFalse(UpdateChecker.isNewer("ultima", "1.0.0"))
        // Quien tiene la beta se entera cuando sale la estable
        assertTrue(UpdateChecker.isNewer("v1.0.0", "1.0.0-beta.1"))
        assertFalse(UpdateChecker.isNewer("v1.0.0-beta.1", "1.0.0"))
        assertFalse(UpdateChecker.isNewer("v1.0.0-beta.1", "1.0.0-beta.1"))
    }

    @Test
    fun `solo toma un tag con forma de version`() {
        val json = """{"html_url":"x","tag_name":"v1.2.0","body":"dice \"tag_name\": \"v9.9.9\""}"""
        assertEquals("v1.2.0", UpdateChecker.tagOf(json))
        assertNull(UpdateChecker.tagOf("""{"tag_name":"v1.0/../../evil"}"""))
        assertNull(UpdateChecker.tagOf("""{"message":"Not Found"}"""))
        assertNull(UpdateChecker.tagOf("<html>portal cautivo</html>"))
    }

    @Test
    fun `consulta una vez por dia`() {
        val day = UpdateChecker.INTERVAL_MS
        assertTrue(UpdateChecker.isDue(now = 5_000L, last = 0L))
        assertFalse(UpdateChecker.isDue(now = day, last = 1L))
        assertTrue(UpdateChecker.isDue(now = day + 1L, last = 1L))
        assertTrue(UpdateChecker.isDue(now = 10L, last = day))
    }

    @Test
    fun `un intento fallido tambien cuenta para el limite diario y conserva lo que se sabia`() {
        AppSettings.init(MemoryContext())
        var calls = 0
        UpdateChecker.check(now = 1_000L, current = "1.0.0") { calls++; UpdateChecker.Answer("v1.1.0") }
        val nextDay = 1_000L + UpdateChecker.INTERVAL_MS
        UpdateChecker.check(now = nextDay, current = "1.0.0") { calls++; null }
        UpdateChecker.check(now = nextDay + 1, current = "1.0.0") { calls++; null }
        assertEquals(2, calls)
        assertEquals("v1.1.0", UpdateChecker.newVersion.value)
    }

    @Test
    fun `si se apaga durante la consulta no aparece el aviso`() {
        AppSettings.init(MemoryContext())
        UpdateChecker.check(now = 1_000L, current = "1.0.0") {
            AppSettings.setCheckUpdates(false)
            UpdateChecker.check(now = 1_000L, current = "1.0.0") { null }
            UpdateChecker.Answer("v1.1.0")
        }
        assertNull(UpdateChecker.newVersion.value)
        AppSettings.setCheckUpdates(true)
    }

    @Test
    fun `el pedido no manda datos y falla en silencio`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"tag_name":"v1.1.0"}"""))
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.start()
        val client = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
        val url = server.url("/releases/latest").toString()
        try {
            assertEquals(UpdateChecker.Answer("v1.1.0"), UpdateChecker.fetchLatest(client, url))
            val sent = server.takeRequest()
            assertEquals("Castly", sent.getHeader("User-Agent"))
            assertEquals("/releases/latest", sent.path)
            assertNull(sent.getHeader("Cookie"))
            assertEquals(UpdateChecker.Answer(null), UpdateChecker.fetchLatest(client, url))
            assertNull(UpdateChecker.fetchLatest(client, url))
            assertNull(UpdateChecker.fetchLatest(client, url))
        } finally {
            server.shutdown()
        }
        assertNull(UpdateChecker.fetchLatest(client, "esto no es una url"))
    }
}
