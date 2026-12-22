package com.personal.castly.core.stream

import com.personal.castly.cast.WebReceiverController
import com.personal.castly.core.stream.WebReceiverJson.bool
import com.personal.castly.core.stream.WebReceiverJson.int
import com.personal.castly.core.stream.WebReceiverJson.long
import com.personal.castly.core.stream.WebReceiverJson.str
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class WebReceiverEngineTest {

    @Test
    fun `emparejamiento por token QR vincula una sola vez y cierra la ventana`() {
        var now = 1_000L
        val engine = WebReceiverEngine { now }
        val info = engine.openPairing("192.168.0.10", 46000)

        assertTrue(engine.isPairingOpen())
        assertTrue(info.qrUrl.startsWith("http://192.168.0.10:46000/tv/"))
        val token = info.qrUrl.substringAfterLast('/')

        val bad = engine.pairWithToken("INCORRECTO00", "192.168.0.55", "Mozilla/5.0 Chrome/130 Windows")
        assertTrue(bad is WebReceiverEngine.PairResult.Invalid)
        assertTrue(engine.isPairingOpen())

        val ok = engine.pairWithToken(token, "/192.168.0.55", "Mozilla/5.0 Chrome/130.0.0.0 Windows NT 10.0")
        assertTrue(ok is WebReceiverEngine.PairResult.Ok)
        ok as WebReceiverEngine.PairResult.Ok
        assertEquals("Chrome · Windows", ok.deviceName)
        assertFalse(engine.isPairingOpen())
        assertTrue(engine.isConnected())

        assertTrue(engine.isAuthorized("192.168.0.55", ok.clientToken))
        assertTrue(engine.isAuthorized("::ffff:192.168.0.55", ok.clientToken))
        assertFalse(engine.isAuthorized("192.168.0.56", ok.clientToken))
        assertFalse(engine.isAuthorized("192.168.0.55", "otro-token"))

        // Un segundo intento con el mismo QR ya está cerrado
        assertEquals(WebReceiverEngine.PairResult.Closed, engine.pairWithToken(token, "192.168.0.56", null))
    }

    @Test
    fun `cinco intentos fallidos de PIN rotan codigo y aplican cooldown`() {
        val clock = AtomicLong(10_000L)
        val engine = WebReceiverEngine { clock.get() }
        val info = engine.openPairing("192.168.0.10", 46000)
        val firstPin = info.pin
        val wrongPin = if (firstPin == "0000") "9999" else "0000"

        repeat(4) { attempt ->
            val res = engine.pairWithPin(wrongPin, "192.168.0.20", null) as WebReceiverEngine.PairResult.Invalid
            assertFalse(res.rotated)
            assertEquals(WebReceiverEngine.MAX_PIN_ATTEMPTS - 1 - attempt, res.remainingAttempts)
        }

        val fifth = engine.pairWithPin(wrongPin, "192.168.0.20", null) as WebReceiverEngine.PairResult.Invalid
        assertTrue(fifth.rotated)
        assertEquals(0, fifth.remainingAttempts)
        val newPin = engine.state.value.pairing?.pin
        assertNotNull(newPin)
        assertNotEquals(info.qrUrl, engine.state.value.pairing?.qrUrl)

        // Durante el cooldown se bloquea incluso el PIN correcto
        assertEquals(WebReceiverEngine.PairResult.Cooldown, engine.pairWithPin(newPin!!, "192.168.0.20", null))

        clock.addAndGet(WebReceiverEngine.ROTATE_COOLDOWN_MS + 10L)
        val ok = engine.pairWithPin(newPin, "192.168.0.20", "SamsungBrowser SmartTV Tizen")
        assertTrue(ok is WebReceiverEngine.PairResult.Ok)
        assertEquals("Navegador Samsung TV", (ok as WebReceiverEngine.PairResult.Ok).deviceName)
    }

    @Test
    fun `la espera entre codigos crece y el PIN se bloquea hasta que el usuario genera otro`() {
        val clock = AtomicLong(10_000L)
        val engine = WebReceiverEngine { clock.get() }
        engine.openPairing("192.168.0.10", 46000)
        fun wrongPin() = if (engine.state.value.pairing?.pin == "0000") "9999" else "0000"

        // Cuatro códigos quemados: 2 s, 4 s, 8 s y 16 s de espera
        for (rotation in 0 until 4) {
            repeat(WebReceiverEngine.MAX_PIN_ATTEMPTS) { engine.pairWithPin(wrongPin(), "192.168.0.20", null) }
            val wait = WebReceiverEngine.ROTATE_COOLDOWN_MS shl rotation
            clock.addAndGet(wait - 1L)
            assertEquals(WebReceiverEngine.PairResult.Cooldown, engine.pairWithPin(wrongPin(), "192.168.0.20", null))
            clock.addAndGet(1L)
        }

        repeat(4) { engine.pairWithPin(wrongPin(), "192.168.0.20", null) }
        assertEquals(WebReceiverEngine.PairResult.Locked, engine.pairWithPin(wrongPin(), "192.168.0.20", null))
        assertEquals("", engine.state.value.pairing?.pin)
        // Ni esperando ni cambiando de IP se puede seguir probando
        clock.addAndGet(3_600_000L)
        assertEquals(WebReceiverEngine.PairResult.Locked, engine.pairWithPin("1234", "192.168.0.99", null))

        val info = engine.openPairing("192.168.0.10", 46000)
        assertTrue(engine.pairWithPin(info.pin, "192.168.0.20", null) is WebReceiverEngine.PairResult.Ok)
    }

    @Test
    fun `con el PIN bloqueado el QR sigue vinculando`() {
        val clock = AtomicLong(10_000L)
        val engine = WebReceiverEngine { clock.get() }
        engine.openPairing("192.168.0.10", 46000)
        repeat(WebReceiverEngine.MAX_TOTAL_PIN_FAILURES) {
            val wrong = if (engine.state.value.pairing?.pin == "0000") "9999" else "0000"
            engine.pairWithPin(wrong, "192.168.0.20", null)
            clock.addAndGet(60_000L)
        }
        val token = engine.state.value.pairing!!.qrUrl.substringAfterLast('/')
        assertTrue(engine.pairWithToken(token, "192.168.0.20", null) is WebReceiverEngine.PairResult.Ok)
    }

    @Test
    fun `long poll despierta al instante reemplaza poll previo y reinicia telemetria en Load y Stop`() {
        val engine = WebReceiverEngine { 100_000L }
        val info = engine.openPairing("127.0.0.1", 46000)
        val ok = engine.pairWithPin(info.pin, "127.0.0.1", "Mozilla/5.0 Firefox/131.0 Linux") as WebReceiverEngine.PairResult.Ok

        assertTrue(
            engine.updateTelemetry(
                "127.0.0.1",
                ok.clientToken,
                WebReceiverTelemetry(
                    state = "PLAYING",
                    positionMs = 45_000L,
                    durationMs = 120_000L,
                    volume = 80,
                    muted = false,
                    trackUri = "http://127.0.0.1:46000/old/stream.ts",
                    mseSupported = true
                )
            )
        )
        assertEquals(true, engine.currentBrowser()?.mseSupported)

        val pool = Executors.newFixedThreadPool(2)
        try {
            val pollReady = CountDownLatch(1)
            val olderResult = pool.submit<WebReceiverEngine.PollResult> {
                pollReady.countDown()
                engine.awaitCommands(0L, 5_000L, "127.0.0.1", ok.clientToken)
            }
            assertTrue(pollReady.await(2, TimeUnit.SECONDS))
            Thread.sleep(60)

            val newerPollReady = CountDownLatch(1)
            val newerResult = pool.submit<WebReceiverEngine.PollResult> {
                newerPollReady.countDown()
                engine.awaitCommands(0L, 5_000L, "127.0.0.1", ok.clientToken)
            }
            assertTrue(newerPollReady.await(2, TimeUnit.SECONDS))
            Thread.sleep(60)

            val seq = engine.enqueue(
                WebReceiverCommand.Load(
                    url = "/new/stream.ts",
                    trackUri = "http://127.0.0.1:46000/new/stream.ts",
                    title = "Película \"Test\" \n2026",
                    mimeType = "video/mp2t",
                    mode = "mpegts_vod",
                    seekable = true,
                    durationMs = 300_000L,
                    startOffsetMs = 0L,
                    subtitlesUrl = "/new/sub.vtt",
                    isScreenMirror = false
                )
            )
            // Al encolar Load la telemetría pasa al instante a TRANSITIONING/0ms sin heredar la posición vieja
            val snapped = engine.currentTelemetry()!!
            assertEquals("TRANSITIONING", snapped.state)
            assertEquals(0L, snapped.positionMs)
            assertEquals(80, snapped.volume)
            assertEquals("http://127.0.0.1:46000/new/stream.ts", snapped.trackUri)

            val oldPoll = olderResult.get(3, TimeUnit.SECONDS) as WebReceiverEngine.PollResult.Ok
            assertTrue("El poll viejo debe ceder al más nuevo", oldPoll.commandsJson.isEmpty())

            val activePoll = newerResult.get(3, TimeUnit.SECONDS) as WebReceiverEngine.PollResult.Ok
            assertEquals(seq, activePoll.seq)
            assertEquals(1, activePoll.commandsJson.size)
            assertTrue(engine.awaitDelivered(seq, 200L))

            val parsedCmd = WebReceiverJson.parseObject(activePoll.commandsJson.first())
            assertEquals("load", parsedCmd.str("type"))
            assertEquals("Película \"Test\" \n2026", parsedCmd.str("title"))
            assertEquals("/new/sub.vtt", parsedCmd.str("subtitlesUrl"))

            engine.enqueue(WebReceiverCommand.Stop)
            assertEquals("STOPPED", engine.currentTelemetry()?.state)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `cliente expira tras CLIENT_TIMEOUT_MS y dispara onAutoIdle`() {
        val clock = AtomicLong(1_000L)
        val idleCalls = AtomicInteger(0)
        val engine = WebReceiverEngine { clock.get() }.apply {
            onAutoIdle = { idleCalls.incrementAndGet() }
        }
        val info = engine.openPairing("192.168.0.10", 46000)
        engine.pairWithPin(info.pin, "192.168.0.44", null)
        assertTrue(engine.isConnected())

        clock.addAndGet(WebReceiverEngine.CLIENT_TIMEOUT_MS + 1L)
        assertFalse(engine.isConnected())
        assertNull(engine.currentTelemetry())
        assertEquals(1, idleCalls.get())
        assertNull(engine.state.value.connected)
    }

    @Test
    fun `friendlyBrowserName y WebReceiverJson manejan variantes reales`() {
        assertEquals("Navegador LG TV", friendlyBrowserName("Mozilla/5.0 (Web0S; Linux/SmartTV) AppleWebKit/537.36"))
        assertEquals("Fire TV · Silk", friendlyBrowserName("Mozilla/5.0 (Linux; Android 9; AFTMM) Silk/120.1"))
        assertEquals("Safari · Mac", friendlyBrowserName("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 Safari/605.1.15"))
        assertEquals("Edge · Windows", friendlyBrowserName("Mozilla/5.0 (Windows NT 10.0) AppleWebKit/537.36 Chrome/130.0 Edg/130.0"))
        assertEquals("Navegador Android TV", friendlyBrowserName("Mozilla/5.0 (Linux; Android TV; Chromecast)"))
        assertEquals("Navegador web", friendlyBrowserName(null))

        val json = """{"state":"PLAYING","positionMs":12345.8,"volume":75,"muted":false,"nested":{"a":1},"title":"A\\B \"C\"\u00f1"}"""
        val parsed = WebReceiverJson.parseObject(json)
        assertEquals("PLAYING", parsed.str("state"))
        assertEquals(12345L, parsed.long("positionMs"))
        assertEquals(75, parsed.int("volume"))
        assertEquals(false, parsed.bool("muted"))
        assertEquals("A\\B \"C\"ñ", parsed.str("title"))

        assertEquals(listOf("video/mp2t", "video/mpeg"), WebReceiverController.mimeTypesFor(listOf("video/mpeg", "video/mp2t")))
        assertEquals("/abc123/stream.ts", WebReceiverController.toRelativePath("http://192.168.0.10:46000/abc123/stream.ts"))
    }

    @Test
    fun `displayPrefs velocidad y nativeHlsSupported encolan rate y display y persisten preferencias visuales`() {
        val engine = WebReceiverEngine { 50_000L }
        engine.initDisplayPrefs(
            WebReceiverDisplayPrefs(
                playbackRate = 1.5f,
                aspectFit = WebAspectFit.COVER,
                subtitleSize = WebSubtitleSize.LARGE,
                subtitleColor = WebSubtitleColor.YELLOW,
                subtitleBackground = WebSubtitleBackground.SOFT
            )
        )
        assertEquals(1.0f, engine.displayPrefs.value.playbackRate, 0.001f)
        assertEquals(WebAspectFit.COVER, engine.displayPrefs.value.aspectFit)
        assertFalse("Sin receptor vinculado setPlaybackRate devuelve false", engine.setPlaybackRate(1.5f))

        val info = engine.openPairing("192.168.0.10", 46000)
        val ok = engine.pairWithToken(
            info.qrUrl.substringAfterLast('/'),
            "192.168.0.44",
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0) AppleWebKit/605.1.15 Safari/604.1"
        ) as WebReceiverEngine.PairResult.Ok
        assertEquals(1.0f, engine.displayPrefs.value.playbackRate, 0.001f)

        assertTrue(
            engine.updateTelemetry(
                "192.168.0.44",
                ok.clientToken,
                WebReceiverTelemetry(
                    state = "STOPPED",
                    mseSupported = false,
                    nativeHlsSupported = true
                )
            )
        )
        assertEquals(false, engine.currentBrowser()?.mseSupported)
        assertEquals(true, engine.currentBrowser()?.nativeHlsSupported)

        assertTrue(engine.setPlaybackRate(1.5f))
        assertEquals(1.5f, engine.displayPrefs.value.playbackRate, 0.001f)
        engine.setDisplayPrefs(
            aspectFit = WebAspectFit.FILL,
            subtitleSize = WebSubtitleSize.SMALL,
            subtitleColor = WebSubtitleColor.WHITE,
            subtitleBackground = WebSubtitleBackground.NONE
        )

        val poll = engine.awaitCommands(0L, 1_000L, "192.168.0.44", ok.clientToken) as WebReceiverEngine.PollResult.Ok
        assertEquals(2, poll.commandsJson.size)
        val rateCmd = WebReceiverJson.parseObject(poll.commandsJson[0])
        assertEquals("rate", rateCmd.str("type"))
        assertEquals(1.5, (rateCmd["rate"] as Number).toDouble(), 0.001)

        val displayCmd = WebReceiverJson.parseObject(poll.commandsJson[1])
        assertEquals("display", displayCmd.str("type"))
        assertEquals("fill", displayCmd.str("aspectFit"))
        assertEquals("small", displayCmd.str("subSize"))
        assertEquals("white", displayCmd.str("subColor"))
        assertEquals("none", displayCmd.str("subBg"))

        assertTrue(engine.onClientBeaconDisconnect("192.168.0.44", ok.clientToken))
        assertEquals(1.0f, engine.displayPrefs.value.playbackRate, 0.001f)
        assertEquals(WebAspectFit.FILL, engine.displayPrefs.value.aspectFit)
    }
}
