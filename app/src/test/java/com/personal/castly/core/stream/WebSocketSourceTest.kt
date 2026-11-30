package com.personal.castly.core.stream

import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL

/** Players JSMpeg (sportplus.watch): MPEG-TS por WebSocket, reenviado al TV como un .ts continuo. */
class WebSocketSourceTest {

    private lateinit var site: MockWebServer
    private var port = 0

    @Before
    fun setUp() {
        site = MockWebServer().apply { start() }
        port = MediaStreamServer.start(UpstreamClient())
    }

    @After
    fun tearDown() {
        MediaStreamServer.stop()
        site.shutdown()
    }

    private fun tsPackets(count: Int, fill: Int): ByteArray =
        ByteArray(188 * count) { i -> if (i % 188 == 0) 0x47 else fill.toByte() }

    private fun wsUrl() = "ws://127.0.0.1:${site.port}/live?token=abc"

    private fun tvGet(session: MediaStreamServer.Session, maxBytes: Int): Pair<Int, ByteArray> = Socket().use { s ->
        s.connect(InetSocketAddress("127.0.0.1", port), 5_000)
        s.soTimeout = 30_000
        val path = URL(MediaStreamServer.urlFor(session)).file
        s.getOutputStream().apply { write("GET $path HTTP/1.1\r\nHost: tv\r\nConnection: close\r\n\r\n".toByteArray()); flush() }
        val input = s.getInputStream()
        val status = readLine(input).split(' ')[1].toInt()
        while (readLine(input).isNotEmpty()) Unit
        val body = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (body.size() < maxBytes) {
            val read = input.read(buffer)
            if (read < 0) break
            body.write(buffer, 0, read)
        }
        status to body.toByteArray()
    }

    private fun readLine(input: InputStream): String {
        val out = ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) out.write(c)
        }
        return out.toString(Charsets.ISO_8859_1.name())
    }

    @Test
    fun tvReceivesTheSocketAsContinuousTs() {
        // El primer mensaje empieza a mitad de un paquete: el TV recibe desde el primer 0x47
        val first = byteArrayOf(1, 2, 3) + tsPackets(2, 1)
        val second = tsPackets(3, 2)
        site.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                webSocket.send(first.toByteString())
                webSocket.send(second.toByteString())
            }
        }))
        val session = MediaStreamServer.prepareWebSocket(wsUrl(), mapOf("Origin" to "https://player.example"))
        assertTrue(MediaStreamServer.urlFor(session).endsWith("/live.ts"))
        assertTrue(session.isLive)

        val (status, body) = tvGet(session, 188 * 5)
        assertEquals(200, status)
        assertArrayEquals(tsPackets(2, 1) + second, body)
        val handshake = site.takeRequest()
        assertEquals("https://player.example", handshake.getHeader("Origin"))
        assertEquals("/live?token=abc", handshake.path)
    }

    @Test
    fun whenTheSiteRejectsThePhoneThePageRelaysItsSocket() {
        site.enqueue(MockResponse().setResponseCode(403))
        val session = MediaStreamServer.prepareWebSocket(wsUrl(), emptyMap())
        var relayed = false
        MediaStreamServer.onPageRelay = { relayed = true }
        val page = Thread {
            // El script de la página pregunta cada segundo si el celular quiere los datos
            while (!PageRelay.isWanted(wsUrl())) Thread.sleep(50)
            repeat(4) { PageRelay.push(wsUrl(), tsPackets(1, it)) }
        }.apply { start() }

        val (status, body) = tvGet(session, 188 * 4)
        page.join(5_000)
        assertEquals(200, status)
        assertArrayEquals(tsPackets(1, 0) + tsPackets(1, 1) + tsPackets(1, 2) + tsPackets(1, 3), body)
        assertTrue(relayed)
        MediaStreamServer.onPageRelay = null
    }

    @Test
    fun alignToTsSkipsGarbageAndRejectsNonTs() {
        val packets = tsPackets(2, 9)
        assertArrayEquals(packets, ByteQueueStream.alignToTs(byteArrayOf(0x47, 5) + packets))
        assertArrayEquals(packets, ByteQueueStream.alignToTs(packets))
        assertNull(ByteQueueStream.alignToTs("jsmp".toByteArray() + ByteArray(400)))
    }

    @Test
    fun streamEndsWithTheSocketError() {
        val stream = ByteQueueStream(1_000)
        stream.offer(tsPackets(1, 0))
        stream.fail("el WebSocket se cerró (1000)")
        assertTrue(stream.awaitData(10))
        assertEquals(188, stream.readNBytes(188).size)
        val error = runCatching { stream.read() }.exceptionOrNull()
        assertTrue(error is IOException && "1000" in error.message.orEmpty())
    }

    @Test
    fun silentSocketTimesOut() {
        val stream = ByteQueueStream(200)
        assertFalse(stream.awaitData(50))
        assertTrue(runCatching { stream.read() }.exceptionOrNull() is IOException)
    }
}
