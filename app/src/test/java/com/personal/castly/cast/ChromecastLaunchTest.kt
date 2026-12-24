package com.personal.castly.cast

import com.personal.castly.cast.CastV2Protocol.CastJson
import com.personal.castly.cast.CastV2Protocol.CastJson.int
import com.personal.castly.cast.CastV2Protocol.CastJson.str
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Cómo abren el reproductor distintos receptores Cast. Caso real (Google TV "Smart TV", dic 2026): el
 * LAUNCH quedó sin respuesta con su requestId y el envío se cortó a los 12 s sin que el TV pidiera nada.
 */
class ChromecastLaunchTest {

    private enum class LaunchStyle {
        /** Contesta el LAUNCH con su requestId (Chromecast clásico). */
        REPLY,
        /** No contesta el LAUNCH: solo difunde RECEIVER_STATUS con requestId 0 cuando la app abrió. */
        BROADCAST_ONLY,
        /** No contesta ni difunde: solo se entera quien vuelve a preguntar GET_STATUS. */
        POLL_ONLY,
        /** El primer LAUNCH vuelve con LAUNCH_ERROR CANCELLED; el segundo abre. */
        CANCEL_ONCE,
        /** Nunca abre la app. */
        NEVER
    }

    private class FakeReceiver(private val style: LaunchStyle, private val launchDelayMs: Long) : AutoCloseable {
        val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
        val received = CopyOnWriteArrayList<String>()
        @Volatile private var appRunning = false
        @Volatile private var launches = 0

        init {
            thread(isDaemon = true, name = "fake-cast-$style") {
                runCatching { server.accept() }.getOrNull()?.use { sock ->
                    val input = BufferedInputStream(sock.getInputStream())
                    val out = sock.getOutputStream()
                    val lock = Any()
                    fun send(dest: String, ns: String, json: String) = synchronized(lock) {
                        CastV2Protocol.writeFramed(out, CastV2Protocol.CastMessage("receiver-0", dest, ns, json))
                    }
                    while (!sock.isClosed) {
                        val msg = runCatching { CastV2Protocol.readFramed(input) }.getOrNull() ?: break
                        val payload = CastJson.parseObject(msg.payloadUtf8.orEmpty()) ?: continue
                        val type = payload.str("type").orEmpty()
                        val reqId = payload.int("requestId")
                        received += "${msg.namespace.substringAfterLast('.')}:$type"
                        when {
                            msg.namespace == CastV2Protocol.NS_HEARTBEAT && type == "PING" ->
                                send(msg.sourceId, CastV2Protocol.NS_HEARTBEAT, CastV2Protocol.pongJson())
                            msg.namespace == CastV2Protocol.NS_RECEIVER && type == "GET_STATUS" ->
                                send(msg.sourceId, CastV2Protocol.NS_RECEIVER, status(reqId))
                            msg.namespace == CastV2Protocol.NS_RECEIVER && type == "LAUNCH" -> {
                                if (style == LaunchStyle.NEVER) continue
                                val src = msg.sourceId
                                if (style == LaunchStyle.CANCEL_ONCE && launches++ == 0) {
                                    send(src, CastV2Protocol.NS_RECEIVER, CastJson.encode(
                                        linkedMapOf("type" to "LAUNCH_ERROR", "requestId" to reqId, "reason" to "CANCELLED")
                                    ))
                                    continue
                                }
                                thread(isDaemon = true) {
                                    Thread.sleep(launchDelayMs)
                                    appRunning = true
                                    when (style) {
                                        LaunchStyle.REPLY, LaunchStyle.CANCEL_ONCE -> send(src, CastV2Protocol.NS_RECEIVER, status(reqId))
                                        LaunchStyle.BROADCAST_ONLY -> send("*", CastV2Protocol.NS_RECEIVER, status(0))
                                        else -> Unit
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        private fun status(reqId: Int?): String = CastJson.encode(
            linkedMapOf(
                "type" to "RECEIVER_STATUS",
                "requestId" to (reqId ?: 0),
                "status" to mapOf(
                    "isStandBy" to !appRunning,
                    "volume" to mapOf("level" to 0.4, "muted" to false),
                    "applications" to if (appRunning) {
                        listOf(mapOf("appId" to CastV2Protocol.DEFAULT_MEDIA_RECEIVER_APP_ID, "sessionId" to "s1", "transportId" to "web-7"))
                    } else {
                        listOf(mapOf("appId" to "E8C28D3C", "sessionId" to "idle", "transportId" to "idle-1", "isIdleScreen" to true))
                    }
                )
            )
        )

        override fun close() {
            runCatching { server.close() }
        }
    }

    private fun client(fake: FakeReceiver) = ChromecastClient(
        host = "127.0.0.1",
        port = fake.server.localPort,
        heartbeatIntervalMs = 500L,
        heartbeatTimeoutMs = 10_000L,
        socketFactory = { h, p -> Socket(h, p) }
    )

    private fun launch(style: LaunchStyle, delayMs: Long = 300L): Pair<String, FakeReceiver> {
        val fake = FakeReceiver(style, delayMs)
        client(fake).use { c ->
            c.connect()
            return c.ensureMediaApp(timeoutMs = 8_000L) to fake
        }
    }

    @Test
    fun `abre con respuesta directa al LAUNCH`() {
        val (transport, fake) = launch(LaunchStyle.REPLY)
        fake.use { assertEquals("web-7", transport) }
    }

    @Test
    fun `abre cuando el TV solo difunde el estado sin requestId`() {
        val (transport, fake) = launch(LaunchStyle.BROADCAST_ONLY, delayMs = 1_000L)
        fake.use { assertEquals("web-7", transport) }
    }

    @Test
    fun `abre preguntando el estado si el TV no avisa`() {
        val (transport, fake) = launch(LaunchStyle.POLL_ONLY, delayMs = 1_000L)
        fake.use {
            assertEquals("web-7", transport)
            assertTrue(fake.received.count { it == "receiver:GET_STATUS" } >= 2)
        }
    }

    @Test
    fun `reintenta una vez si el LAUNCH vuelve cancelado`() {
        val (transport, fake) = launch(LaunchStyle.CANCEL_ONCE)
        fake.use {
            assertEquals("web-7", transport)
            assertEquals(2, fake.received.count { it == "receiver:LAUNCH" })
        }
    }

    @Test
    fun `CONNECT se presenta con origin y senderInfo`() {
        val json = CastJson.parseObject(CastV2Protocol.connectJson())!!
        assertEquals("CONNECT", json.str("type"))
        assertTrue(json.containsKey("origin"))
        assertTrue(json.containsKey("senderInfo"))
    }

    @Test
    fun `si nunca abre falla con un mensaje claro y deja rastro de lo que mando el TV`() {
        FakeReceiver(LaunchStyle.NEVER, 0).use { fake ->
            client(fake).use { c ->
                c.connect()
                try {
                    c.ensureMediaApp(timeoutMs = 1_500L)
                    fail("no debería abrir")
                } catch (e: IOException) {
                    assertTrue(e.message!!, e.message!!.contains("no abrió el reproductor"))
                    assertTrue(!e.message!!.contains("null"))
                }
                val summary = c.inboundSummary()
                assertTrue(summary, summary.contains("RECEIVER_STATUS apps=E8C28D3C reposo=true"))
            }
        }
    }
}
