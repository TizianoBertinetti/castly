package com.personal.castly.core.subtitles

import java.io.IOException
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenSubtitlesTest {

    private val server = MockWebServer().apply { start() }
    private var token: String? = null
    private val service = OpenSubtitles("clave-de-prueba", server.url("/api/v1/").toString()) { token }

    @After fun stop() = server.shutdown()

    @Test
    fun `entiende los titulos de las paginas`() {
        assertEquals(SubtitleQuery("dark", 1, 3), SubtitleQuery.from("Ver Dark 1x03 online latino | MiSitio"))
        assertEquals(SubtitleQuery("breaking bad", 2, 10), SubtitleQuery.from("Breaking Bad S02E10 HD"))
        assertEquals(SubtitleQuery("la casa", 1, 4), SubtitleQuery.from("La Casa Temporada 1 Capítulo 4"))
        assertEquals(SubtitleQuery("el eternauta"), SubtitleQuery.from("El Eternauta — Película completa"))
        assertEquals("dark 1x03", SubtitleQuery.from("dark 1x03").text)
        assertEquals("un título de puro relleno no queda vacío", "ver online", SubtitleQuery.from("Ver online").name)
    }

    @Test
    fun `busca como pide el servicio y ordena los resultados`() {
        fun item(id: Int, downloads: Int, ai: Boolean = false, files: Int = 1) = """{"attributes":{"language":"es","download_count":$downloads,
            "ai_translated":$ai,"release":"version $id","files":[${List(files) { """{"file_id":${id + it},"file_name":"a.srt"}""" }.joinToString()}],
            "feature_details":{"parent_title":"Dark","title":"Capítulo","season_number":1,"episode_number":3,"year":2017}}}"""
        server.enqueue(MockResponse().setBody("""{"data":[${item(1, 5)},${item(2, 900, ai = true)},${item(3, 70)},${item(40, 999, files = 2)}]}"""))
        val found = service.search(SubtitleQuery("Dark", 1, 3), listOf("es", "ea"))
        assertEquals(listOf(3L, 1L, 2L), found.map { it.fileId })
        assertEquals("Dark 1x03", found.first().title)
        assertTrue(found.last().automatic)
        val request = server.takeRequest()
        assertEquals("/api/v1/subtitles?episode_number=3&languages=ea%2Ces&query=dark&season_number=1", request.path)
        assertEquals("clave-de-prueba", request.getHeader("Api-Key"))
        assertTrue(request.getHeader("User-Agent")!!.matches(Regex("""Castly v\d.*""")))
    }

    @Test
    fun `baja el archivo sin mandarle la clave al otro servidor`() {
        token = "credencial"
        server.enqueue(MockResponse().setBody("""{"link":"${server.url("/archivo.srt")}","remaining":4}"""))
        server.enqueue(MockResponse().setBody("1\n00:00:01,000 --> 00:00:02,000\nhola"))
        assertTrue(String(service.download(77)).endsWith("hola"))
        val ask = server.takeRequest()
        assertEquals("Bearer credencial", ask.getHeader("Authorization"))
        assertTrue(ask.body.readUtf8().contains("\"file_id\":77"))
        val file = server.takeRequest()
        assertNull(file.getHeader("Api-Key"))
        assertNull(file.getHeader("Authorization"))
    }

    @Test
    fun `sin cupo ofrece entrar con una cuenta`() {
        val body = """{"requests":6,"remaining":-1,"message":"quota"}"""
        server.enqueue(MockResponse().setResponseCode(406).setBody(body))
        assertTrue(assertThrows(OpenSubtitles.QuotaException::class.java) { service.download(1) }.canSignIn)
        token = "credencial"
        server.enqueue(MockResponse().setResponseCode(406).setBody(body))
        assertFalse(assertThrows(OpenSubtitles.QuotaException::class.java) { service.download(1) }.canSignIn)
    }

    @Test
    fun `los errores se explican`() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"message":"no"}"""))
        assertEquals("Usuario o contraseña incorrectos", assertThrows(IOException::class.java) { service.signIn("a", "b") }.message)
        server.enqueue(MockResponse().setResponseCode(200).setBody("<html>"))
        assertThrows(IOException::class.java) { service.search(SubtitleQuery("x"), listOf("es")) }
        server.enqueue(MockResponse().setBody("""{"token":"abc"}"""))
        assertEquals("abc", service.signIn("a", "b"))
    }
}
