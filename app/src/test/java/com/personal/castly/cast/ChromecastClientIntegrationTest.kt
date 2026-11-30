package com.personal.castly.cast

import com.personal.castly.cast.CastV2Protocol.CastJson
import com.personal.castly.cast.CastV2Protocol.CastJson.asObj
import com.personal.castly.cast.CastV2Protocol.CastJson.bool
import com.personal.castly.cast.CastV2Protocol.CastJson.double
import com.personal.castly.cast.CastV2Protocol.CastJson.int
import com.personal.castly.cast.CastV2Protocol.CastJson.str
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class ChromecastClientIntegrationTest {

    @Test
    fun `ciclo Cast V2 completo LAUNCH CONNECT LOAD controles heartbeat y LOAD_FAILED`() {
        val server = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
        val receivedTypes = CopyOnWriteArrayList<String>()
        val clientPingSeen = CountDownLatch(1)
        val serverPongSeen = CountDownLatch(1)
        val stopSeen = CountDownLatch(1)
        val lastLoadUrl = AtomicReference<String?>(null)
        val lastVolumeSeen = AtomicInteger(-1)
        val lastMuteSeen = AtomicBoolean(false)
        val failNextLoad = AtomicBoolean(false)

        val serverThread = thread(isDaemon = true, name = "fake-chromecast") {
            server.accept().use { sock ->
                val input = BufferedInputStream(sock.getInputStream())
                val out = sock.getOutputStream()
                var currentLevel = 0.5
                var currentMuted = false
                var appRunning = false
                var mediaState = "IDLE"
                var currentTime = 0.0

                while (!sock.isClosed) {
                    val msg = runCatching { CastV2Protocol.readFramed(input) }.getOrNull() ?: break
                    val payload = CastJson.parseObject(msg.payloadUtf8.orEmpty()) ?: continue
                    val type = payload.str("type").orEmpty()
                    val reqId = payload.int("requestId")
                    receivedTypes += "${msg.destinationId}:$type"

                    when {
                        msg.namespace == CastV2Protocol.NS_HEARTBEAT && type == "PING" -> {
                            clientPingSeen.countDown()
                            CastV2Protocol.writeFramed(
                                out,
                                CastV2Protocol.CastMessage("receiver-0", msg.sourceId, CastV2Protocol.NS_HEARTBEAT, CastV2Protocol.pongJson())
                            )
                        }
                        msg.namespace == CastV2Protocol.NS_HEARTBEAT && type == "PONG" -> {
                            serverPongSeen.countDown()
                        }
                        msg.namespace == CastV2Protocol.NS_RECEIVER && type == "GET_STATUS" -> {
                            CastV2Protocol.writeFramed(
                                out,
                                CastV2Protocol.CastMessage(
                                    "receiver-0",
                                    msg.sourceId,
                                    CastV2Protocol.NS_RECEIVER,
                                    receiverStatusJson(reqId, currentLevel, currentMuted, appRunning)
                                )
                            )
                        }
                        msg.namespace == CastV2Protocol.NS_RECEIVER && type == "LAUNCH" -> {
                            appRunning = true
                            CastV2Protocol.writeFramed(
                                out,
                                CastV2Protocol.CastMessage(
                                    "receiver-0",
                                    msg.sourceId,
                                    CastV2Protocol.NS_RECEIVER,
                                    receiverStatusJson(reqId, currentLevel, currentMuted, appRunning = true)
                                )
                            )
                        }
                        msg.namespace == CastV2Protocol.NS_RECEIVER && type == "SET_VOLUME" -> {
                            val vol = payload["volume"].asObj()
                            vol?.double("level")?.let {
                                currentLevel = it
                                lastVolumeSeen.set((it * 100.0).toInt())
                            }
                            vol?.bool("muted")?.let {
                                currentMuted = it
                                lastMuteSeen.set(it)
                            }
                            CastV2Protocol.writeFramed(
                                out,
                                CastV2Protocol.CastMessage(
                                    "receiver-0",
                                    msg.sourceId,
                                    CastV2Protocol.NS_RECEIVER,
                                    receiverStatusJson(reqId, currentLevel, currentMuted, appRunning)
                                )
                            )
                        }
                        msg.namespace == CastV2Protocol.NS_RECEIVER && type == "STOP" -> {
                            appRunning = false
                            stopSeen.countDown()
                            CastV2Protocol.writeFramed(
                                out,
                                CastV2Protocol.CastMessage(
                                    "receiver-0",
                                    msg.sourceId,
                                    CastV2Protocol.NS_RECEIVER,
                                    receiverStatusJson(reqId, currentLevel, currentMuted, appRunning = false)
                                )
                            )
                        }
                        msg.namespace == CastV2Protocol.NS_MEDIA && type == "LOAD" -> {
                            if (failNextLoad.get()) {
                                CastV2Protocol.writeFramed(
                                    out,
                                    CastV2Protocol.CastMessage(
                                        "web-1",
                                        msg.sourceId,
                                        CastV2Protocol.NS_MEDIA,
                                        CastJson.encode(mapOf("type" to "LOAD_FAILED", "requestId" to reqId, "detailedErrorCode" to 104))
                                    )
                                )
                            } else {
                                val loadedUrl = payload["media"].asObj()?.str("contentId").orEmpty()
                                lastLoadUrl.set(loadedUrl)
                                mediaState = "PLAYING"
                                currentTime = 5.0
                                CastV2Protocol.writeFramed(
                                    out,
                                    CastV2Protocol.CastMessage(
                                        "web-1",
                                        msg.sourceId,
                                        CastV2Protocol.NS_MEDIA,
                                        mediaStatusJson(reqId, mediaState, currentTime, loadedUrl)
                                    )
                                )
                                // Probar PING iniciado por el Chromecast hacia Castly
                                CastV2Protocol.writeFramed(
                                    out,
                                    CastV2Protocol.CastMessage("receiver-0", msg.sourceId, CastV2Protocol.NS_HEARTBEAT, CastV2Protocol.pingJson())
                                )
                            }
                        }
                        msg.namespace == CastV2Protocol.NS_MEDIA && type == "GET_STATUS" -> {
                            CastV2Protocol.writeFramed(
                                out,
                                CastV2Protocol.CastMessage(
                                    "web-1",
                                    msg.sourceId,
                                    CastV2Protocol.NS_MEDIA,
                                    mediaStatusJson(reqId, mediaState, currentTime, lastLoadUrl.get().orEmpty())
                                )
                            )
                        }
                        msg.namespace == CastV2Protocol.NS_MEDIA && type == "PAUSE" -> {
                            mediaState = "PAUSED"
                            CastV2Protocol.writeFramed(
                                out,
                                CastV2Protocol.CastMessage(
                                    "web-1",
                                    msg.sourceId,
                                    CastV2Protocol.NS_MEDIA,
                                    mediaStatusJson(reqId, mediaState, currentTime, lastLoadUrl.get().orEmpty())
                                )
                            )
                        }
                        msg.namespace == CastV2Protocol.NS_MEDIA && type == "PLAY" -> {
                            mediaState = "PLAYING"
                            CastV2Protocol.writeFramed(
                                out,
                                CastV2Protocol.CastMessage(
                                    "web-1",
                                    msg.sourceId,
                                    CastV2Protocol.NS_MEDIA,
                                    mediaStatusJson(reqId, mediaState, currentTime, lastLoadUrl.get().orEmpty())
                                )
                            )
                        }
                        msg.namespace == CastV2Protocol.NS_MEDIA && type == "SEEK" -> {
                            currentTime = payload.double("currentTime") ?: 0.0
                            CastV2Protocol.writeFramed(
                                out,
                                CastV2Protocol.CastMessage(
                                    "web-1",
                                    msg.sourceId,
                                    CastV2Protocol.NS_MEDIA,
                                    mediaStatusJson(reqId, mediaState, currentTime, lastLoadUrl.get().orEmpty())
                                )
                            )
                        }
                    }
                }
            }
        }

        val client = ChromecastClient(
            host = "127.0.0.1",
            port = server.localPort,
            heartbeatIntervalMs = 80L,
            heartbeatTimeoutMs = 3_000L,
            socketFactory = { h, p -> Socket(h, p) }
        )
        try {
            client.connect()
            assertTrue(client.isAlive())

            val loaded = client.load(
                contentUrl = "http://127.0.0.1:46000/s1/playlist.m3u8",
                contentType = "application/x-mpegurl",
                title = "Demo Cast",
                isLive = false,
                hlsSegmentFormat = "ts",
                subtitlesVttUrl = "http://127.0.0.1:46000/s1/sub.vtt"
            )
            assertTrue(loaded.isSuccess)
            assertEquals("PLAYING", loaded.getOrNull()?.playerState)
            assertEquals("http://127.0.0.1:46000/s1/playlist.m3u8", lastLoadUrl.get())

            assertTrue(serverPongSeen.await(2, TimeUnit.SECONDS))
            assertTrue(clientPingSeen.await(2, TimeUnit.SECONDS))

            assertTrue(client.pause())
            assertEquals("PAUSED", client.refreshMediaStatus()?.playerState)

            assertTrue(client.play())
            assertEquals("PLAYING", client.refreshMediaStatus()?.playerState)

            assertTrue(client.seek(42_000L))
            assertEquals(42_000L, client.refreshMediaStatus()?.currentTimeMs)

            assertTrue(client.setVolume(83))
            assertTrue(client.setMute(true))
            assertEquals(83, lastVolumeSeen.get())
            assertEquals(true, lastMuteSeen.get())
            assertEquals(true, client.latestReceiverStatus()?.muted)

            failNextLoad.set(true)
            val failed = client.load(
                contentUrl = "http://127.0.0.1:46000/bad/video.mp4",
                contentType = "video/mp4",
                title = "Bad",
                isLive = false
            )
            assertTrue(failed.isFailure)
            assertFalse(failed.exceptionOrNull()?.message.isNullOrBlank())

            assertTrue(client.stopApp())
            assertTrue(stopSeen.await(2, TimeUnit.SECONDS))
            assertTrue("receiver-0:CONNECT" in receivedTypes)
            assertTrue("receiver-0:LAUNCH" in receivedTypes)
            assertTrue("web-1:CONNECT" in receivedTypes)
            assertTrue("web-1:LOAD" in receivedTypes)
        } finally {
            client.close()
            runCatching { server.close() }
            serverThread.interrupt()
        }
    }

    private fun receiverStatusJson(reqId: Int?, level: Double, muted: Boolean, appRunning: Boolean): String {
        val apps = if (appRunning) {
            listOf(mapOf("appId" to CastV2Protocol.DEFAULT_MEDIA_RECEIVER_APP_ID, "sessionId" to "sess-1", "transportId" to "web-1"))
        } else {
            emptyList()
        }
        return CastJson.encode(
            linkedMapOf(
                "type" to "RECEIVER_STATUS",
                "requestId" to reqId,
                "status" to mapOf(
                    "volume" to mapOf("level" to level, "muted" to muted),
                    "applications" to apps
                )
            )
        )
    }

    private fun mediaStatusJson(reqId: Int?, state: String, currentTimeSec: Double, contentId: String): String =
        CastJson.encode(
            linkedMapOf(
                "type" to "MEDIA_STATUS",
                "requestId" to reqId,
                "status" to listOf(
                    mapOf(
                        "mediaSessionId" to 42L,
                        "playerState" to state,
                        "currentTime" to currentTimeSec,
                        "media" to mapOf("contentId" to contentId, "duration" to 120.0)
                    )
                )
            )
        )
}
