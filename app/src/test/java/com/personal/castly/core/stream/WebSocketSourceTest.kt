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
import java.util.zip.GZIPOutputStream

/** Players JSMpeg: MPEG-TS por WebSocket, reenviado al TV como un .ts continuo. */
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
    fun gzippedMessagesAreDecompressed() {
        val first = tsPackets(3, 4)
        val second = tsPackets(2, 5)
        site.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                webSocket.send(gzip(first).toByteString())
                webSocket.send(gzip(second).toByteString())
            }
        }))
        val session = MediaStreamServer.prepareWebSocket(wsUrl(), emptyMap())
        val (status, body) = tvGet(session, 188 * 5)
        assertEquals(200, status)
        assertArrayEquals(first + second, body)
    }

    @Test
    fun aMessageThatInflatesForeverIsRejected() {
        val bomb = gzip(ByteArray(20 * 1024 * 1024))
        assertTrue(bomb.size < 100_000)
        assertTrue(runCatching { ByteQueueStream.gunzipIfNeeded(bomb) }.exceptionOrNull() is java.io.IOException)
    }

    private fun gzip(bytes: ByteArray): ByteArray =
        ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()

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

    @Test
    fun closeWakesBlockedReaderAndAwaitDataImmediately() {
        val stream = ByteQueueStream(10_000)
        val started = java.util.concurrent.CountDownLatch(1)
        val result = java.util.concurrent.atomic.AtomicInteger(-99)
        val reader = Thread {
            started.countDown()
            result.set(stream.read())
        }.apply { start() }
        assertTrue(started.await(1, java.util.concurrent.TimeUnit.SECONDS))
        Thread.sleep(40)
        val start = System.currentTimeMillis()
        stream.close()
        reader.join(1_000)
        val elapsed = System.currentTimeMillis() - start
        assertFalse("reader siguió colgado", reader.isAlive)
        assertEquals(-1, result.get())
        assertFalse(stream.awaitData(1_000))
        assertTrue("tardó $elapsed ms en despertar", elapsed < 1_000)
    }

    @Test
    fun failSucceedsEvenWhenQueueIsFull() {
        val stream = ByteQueueStream(500)
        // Más de 16 MiB: la cola se llena y descarta
        repeat(100) { stream.offer(tsPackets(1_000, it)) }
        stream.fail("corte por servidor")
        while (true) {
            try {
                val b = ByteArray(188)
                val n = stream.read(b)
                if (n < 0) break
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty(), "corte por servidor" in e.message.orEmpty())
                return
            }
        }
        org.junit.Assert.fail("esperaba IOException al vaciar la cola")
    }

    @Test
    fun alignToTsRejectsShortMessagesAndStraySyncNearEnd() {
        assertNull(ByteQueueStream.alignToTs(byteArrayOf(0x47) + ByteArray(186)))
        val bogus = ByteArray(250).apply { this[240] = 0x47 }
        assertNull(ByteQueueStream.alignToTs(bogus))
        val exactOne = tsPackets(1, 7)
        assertArrayEquals(exactOne, ByteQueueStream.alignToTs(exactOne))
    }

    @Test
    fun cancelledFlagAbortsAwaitDataAndNeverOpensPageRelay() {
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val stream = ByteQueueStream(10_000, cancelled)
        Thread {
            Thread.sleep(40)
            cancelled.set(true)
        }.apply { isDaemon = true; start() }
        val start = System.currentTimeMillis()
        assertFalse(stream.awaitData(5_000))
        val elapsed = System.currentTimeMillis() - start
        assertTrue("awaitData tardó $elapsed ms en cancelar", elapsed < 1_000)

        // End-to-end: si se cancela el stream mientras el WS directo espera datos, nunca abre PageRelay.
        // Abrir un relay reemplaza al anterior: el centinela delata incluso uno abierto y cerrado enseguida
        val directWait = MediaStreamServer.websocketDirectWaitMs
        MediaStreamServer.websocketDirectWaitMs = 600
        val sentinelUrl = "ws://centinela.example/live"
        val sentinel = PageRelay.open(sentinelUrl)
        site.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
        val wsTarget = "ws://127.0.0.1:${site.port}/live?tok=cancel"
        val session = MediaStreamServer.prepareWebSocket(wsTarget, emptyMap())
        val socket = Socket("127.0.0.1", port).apply {
            soTimeout = 5_000
            val path = URL(MediaStreamServer.urlFor(session)).file
            getOutputStream().apply {
                write("GET $path HTTP/1.1\r\nHost: tv\r\nConnection: close\r\n\r\n".toByteArray())
                flush()
            }
        }
        Thread.sleep(150)
        MediaStreamServer.cancelActiveStreams()
        socket.close()
        Thread.sleep(900) // ya pasó la espera directa
        assertFalse(PageRelay.isWanted(wsTarget))
        assertTrue("se abrió el relay de la página", PageRelay.isWanted(sentinelUrl))
        sentinel.close()
        MediaStreamServer.websocketDirectWaitMs = directWait
    }

    @Test
    fun shortFramesAccumulateAndOverflowKeeps188ByteAlignmentAndPageRelayIsolatesUrls() {
        val stream = ByteQueueStream(1_000)
        // Tres fragmentos de 100 B (< 188 B) que forman paquetes TS alineados (100+100+100=300 -> 1 paquete de 188 B + 112 B)
        val combined = byteArrayOf(1, 2, 3, 4) + tsPackets(3, 5)
        var pos = 0
        while (pos < combined.size) {
            val end = minOf(pos + 100, combined.size)
            stream.offer(combined.copyOfRange(pos, end))
            pos = end
        }
        // Más de 16 MiB en mensajes partidos (desborde de cola): se pierde lo más viejo y sigue alineado
        repeat(100) {
            val block = tsPackets(1_000, it + 10)
            stream.offer(block.copyOfRange(0, 94_001))
            stream.offer(block.copyOfRange(94_001, block.size))
        }
        stream.fail("fin")
        val collected = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (true) {
            try {
                val n = stream.read(buf)
                if (n < 0) break
                collected.write(buf, 0, n)
            } catch (_: IOException) {
                break
            }
        }
        val bytes = collected.toByteArray()
        assertTrue("la cola no respeta el tope: ${bytes.size}", bytes.size in 188..16 * 1024 * 1024)
        assertTrue("no descartó lo más viejo", bytes[1] > 10)
        assertEquals("lo último se conserva", 109.toByte(), bytes.last())
        assertEquals(0, bytes.size % 188)
        for (i in bytes.indices step 188) assertEquals(0x47.toByte(), bytes[i])

        // PageRelay: un push con la URL vieja no se mete en un stream recién abierto para otra URL
        val oldUrl = "ws://a.example/live"
        val newUrl = "ws://b.example/live"
        val oldStream = PageRelay.open(oldUrl)
        val newStream = PageRelay.open(newUrl)
        PageRelay.push(oldUrl, tsPackets(1, 7))
        assertFalse(newStream.awaitData(30))
        PageRelay.push(newUrl, tsPackets(1, 8))
        assertTrue(newStream.awaitData(100))
        oldStream.close()
        newStream.close()
    }

    @Test
    fun aLongFirstMessageIsNotTrimmedBeforeLookingForTheStart() {
        val stream = ByteQueueStream(1_000)
        val packets = tsPackets(20, 3)
        stream.offer(byteArrayOf(1, 2, 3) + packets)
        stream.fail("fin")
        assertArrayEquals(packets, stream.readNBytes(packets.size))
    }
}
