package com.personal.castly

import android.os.SystemClock
import android.webkit.WebView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.sniffer.WebViewTimers
import com.personal.castly.ui.browser.EpisodePageLoader
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * La página oculta que abre el próximo capítulo, en un WebView de verdad y sin ninguna pantalla
 * abierta (como con la app en segundo plano). La serie se sirve desde el propio equipo; el video es
 * un HLS público de prueba, así que necesita internet.
 */
@RunWith(AndroidJUnit4::class)
class EpisodePageLoaderInstrumentedTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val base = "http://127.0.0.1:${server.localPort}"

    private val play = "fetch('$HLS')"
    private val pages = mapOf(
        // El link al próximo aparece tarde, como en las páginas que lo arman con JavaScript
        "/serie/1x02" to """<title>Serie 1x02</title><a href="/serie/1x01">1</a>
            <script>setTimeout(function () { $play }, 800);
            setTimeout(function () { document.body.insertAdjacentHTML('beforeend', '<a href="/serie/1x03">3</a>') }, 1500)</script>""",
        "/serie/1x03" to """<title>Serie 1x03</title><a href="/serie/1x02">2</a>
            <div style="height:2500px"></div>
            <iframe src="/player" width="640" height="360"></iframe>""",
        // El player no pide nada hasta que lo tocan, y además intenta irse a una publicidad
        "/player" to """<body style="margin:0;height:100vh" onclick="if (!window.ya) { window.ya = 1; $play;
            window.open('https://publicidad.example/'); top.location = 'https://publicidad.example/' }">play</body>""",
        "/serie/1x04" to "<title>Serie 1x04</title>Próximamente"
    )

    @Before
    fun serve() {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    runCatching {
                        socket.use {
                            val path = it.getInputStream().bufferedReader().readLine().split(' ')[1]
                            val page = pages[path]
                            val body = "<!doctype html><meta charset=utf-8><body>${page.orEmpty()}".toByteArray()
                            it.getOutputStream().write(
                                ("HTTP/1.1 ${if (page == null) "404 No" else "200 OK"}\r\nContent-Type: text/html\r\n" +
                                    "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray() + body
                            )
                        }
                    }
                }
            }
        }
    }

    @After
    fun stop() = server.close()

    private fun episode(path: String) =
        VideoUrl(base + path, StreamType.UNKNOWN, mapOf("User-Agent" to "Mozilla/5.0 CastlyTest"), pageUrl = base + path)

    private suspend fun load(path: String) = EpisodePageLoader.load(instrumentation.targetContext, episode(path))

    @Test
    fun encuentraElVideoYElCapituloQueSigue() = runBlocking {
        val video = load("/serie/1x02")
        assertNotNull(video)
        assertEquals(HLS, video!!.url)
        assertEquals(StreamType.HLS, video.type)
        assertEquals("Serie 1x02", video.title)
        assertEquals("$base/serie/1x02", video.pageUrl)
        assertEquals("$base/serie/1x03", video.nextPage)
        assertEquals("Mozilla/5.0 CastlyTest", video.headers.entries.first { it.key.equals("user-agent", true) }.value)
    }

    @Test
    fun tocaElPlayerSiHaceFaltaYNoSeVaALaPublicidad() = runBlocking {
        val video = load("/serie/1x03")
        assertNotNull(video)
        assertEquals(HLS, video!!.url)
        assertEquals("$base/serie/1x03", video.pageUrl)
    }

    @Test
    fun siNoHayVideoSeRindeEnUnTiempoRazonable() = runBlocking {
        val started = SystemClock.elapsedRealtime()
        assertNull(load("/serie/1x04"))
        assertTrue(SystemClock.elapsedRealtime() - started < 60_000)
    }

    /** El navegador frena el JavaScript de todos los WebView al quedar la app en segundo plano. */
    @Test
    fun andaConElNavegadorPausado() = runBlocking {
        lateinit var browser: WebView
        instrumentation.runOnMainSync {
            browser = WebView(instrumentation.targetContext)
            browser.pauseTimers()
            WebViewTimers.pausedByBrowser = true
        }
        try {
            val video = async { load("/serie/1x02") }
            delay(1_000)
            instrumentation.runOnMainSync { browser.pauseTimers() } // y también si pasa en el medio
            assertEquals(HLS, video.await()?.url)
        } finally {
            instrumentation.runOnMainSync {
                WebViewTimers.pausedByBrowser = false
                browser.resumeTimers()
                browser.destroy()
            }
        }
    }

    private companion object {
        const val HLS = "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"
    }
}
