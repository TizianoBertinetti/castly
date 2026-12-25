package com.personal.castly.cast

import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.HlsMediaPlaylist
import com.personal.castly.core.stream.HlsSegment
import com.personal.castly.core.stream.HlsStreamer
import com.personal.castly.core.stream.HlsVariant
import com.personal.castly.core.stream.MediaStreamServer
import com.personal.castly.core.stream.ScreenMirrorHub
import com.personal.castly.core.stream.StreamChoice
import com.personal.castly.core.stream.StreamOptions
import com.personal.castly.core.stream.StreamStats
import com.personal.castly.core.stream.Subtitles
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class CastSessionEngineTest {

    private val activeScopes = mutableListOf<CoroutineScope>()

    @After
    fun tearDown() {
        activeScopes.forEach { it.cancel() }
        activeScopes.clear()
    }

    private fun testDevice(name: String = "Philips TV") = DiscoveredDevice(
        id = "tv-1",
        friendlyName = name,
        manufacturer = "Philips",
        modelName = "43PFG5102",
        address = "192.168.1.50",
        locationUrl = "http://192.168.1.50:49153/description.xml",
        avTransportControlUrl = "http://192.168.1.50:49153/upnp/control/AVTransport1",
        renderingControlUrl = "http://192.168.1.50:49153/upnp/control/RenderingControl1"
    )

    private fun hlsSession(
        durationSec: Double = 120.0,
        startOffsetSec: Double = 0.0,
        height: Int? = 1080
    ): MediaStreamServer.Session {
        val seg = HlsSegment("https://cdn.example.com/s0.ts", durationSec, 0, null, null, false)
        val playlist = HlsMediaPlaylist(6.0, 0, listOf(seg), endList = true, initSegmentUrl = null)
        val variant = HlsVariant("https://cdn.example.com/${height ?: 720}.m3u8", 2_000_000, height, "avc1", null)
        return MediaStreamServer.Session(
            id = "sess-${height ?: 0}",
            kind = MediaStreamServer.Kind.HLS_TS,
            sourceUrl = "https://cdn.example.com/master.m3u8",
            headers = emptyMap(),
            hls = HlsStreamer.Prepared(variant.url, playlist, variant),
            startOffsetSec = startOffsetSec
        )
    }

    private fun mp4Session(): MediaStreamServer.Session = MediaStreamServer.Session(
        id = "sess-mp4",
        kind = MediaStreamServer.Kind.PROGRESSIVE,
        sourceUrl = "https://cdn.example.com/video.mp4",
        headers = emptyMap()
    )

    // Holgado para las máquinas de la CI, más lentas: si la condición se cumple antes, vuelve enseguida
    private suspend fun awaitUntil(timeoutMs: Long = 10_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            delay(10)
        }
        error("Timeout esperando condición en el test tras ${timeoutMs}ms")
    }

    private class FakeCastEnvironment : CastEnvironment {
        val now = AtomicLong(1_000L)
        val serverStarted = AtomicInteger()
        val serverStopped = AtomicInteger()
        val streamsCancelled = AtomicInteger()
        val playbackServiceStopped = AtomicInteger()
        val screenMirrorStopped = AtomicInteger()
        val allowedClients = CopyOnWriteArrayList<String?>()
        val rememberedTvs = CopyOnWriteArrayList<String>()
        val recordedHistory = CopyOnWriteArrayList<Triple<VideoUrl, String, Boolean>>()
        val progressUpdates = CopyOnWriteArrayList<Pair<Long, Long>>()
        val messages = CopyOnWriteArrayList<String>()
        val castCalls = CopyOnWriteArrayList<String>()
        val seekCalls = CopyOnWriteArrayList<Long>()
        val seekHlsCalls = CopyOnWriteArrayList<Double>()
        /** Para que el salto falle, como un archivo convertido cuyo enlace venció. */
        var onSeekHls: () -> Unit = {}
        val seekLiveCalls = CopyOnWriteArrayList<Double>()
        override fun seekLiveHls(session: MediaStreamServer.Session, behindSec: Double): MediaStreamServer.Session {
            seekLiveCalls += behindSec
            return session.copy(id = "vivo-${behindSec.toInt()}", liveBehindSec = behindSec)
        }
        /** A qué tele se le cambió el mudo, en orden. */
        val mutedDevices = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val stoppedDevices = CopyOnWriteArrayList<String>()
        val prepareChoices = CopyOnWriteArrayList<Pair<StreamChoice, Int?>>()
        val rememberedChoices = CopyOnWriteArrayList<Pair<String?, StreamChoice>>()
        val setVolumeCalls = CopyOnWriteArrayList<Int>()
        val setMuteCalls = CopyOnWriteArrayList<Boolean>()
        val queue = Collections.synchronizedList(mutableListOf<VideoUrl>())

        @Volatile var transportInfo: DlnaController.TransportInfo? = DlnaController.TransportInfo("PLAYING", "OK")
        @Volatile var positionInfo: DlnaController.PositionInfo? = DlnaController.PositionInfo(0L, 120_000L, "http://192.168.1.10:46000/s/stream.ts")
        @Volatile var currentVolume: Int? = 25
        @Volatile var currentMuted: Boolean? = false
        @Volatile var setMuteResult: Boolean = true
        @Volatile var resumeAtValue: Long? = null
        @Volatile var hasLan = true
        @Volatile var localIp: String? = "192.168.1.10"
        @Volatile var probedOptions = StreamOptions()
        @Volatile var savedChoice = StreamChoice()
        @Volatile var currentReport: CastReport? = null
        @Volatile var lastMimeCandidates: List<String> = emptyList()
        @Volatile var lastSeekable: Boolean? = null
        @Volatile var interactive: Boolean = true
        @Volatile var powerSave: Boolean = false
        val transportPolls = AtomicInteger()

        var onPrepare: (VideoUrl, StreamChoice, Int?, CastReport) -> Pair<MediaStreamServer.Session, Int?> = { _, choice, autoCap, _ ->
            val h = listOfNotNull(choice.maxHeight, autoCap).minOrNull() ?: 1080
            hlsDurationSession(h) to h
        }
        var onCast: suspend (DiscoveredDevice, String) -> DlnaController.CastResult = { _, _ -> DlnaController.CastResult.Ok }
        var onStopRenderer: suspend (DiscoveredDevice) -> Boolean = { true }
        var onFreshVideo: suspend (VideoUrl) -> VideoUrl? = { it }

        private fun hlsDurationSession(height: Int): MediaStreamServer.Session {
            val seg = HlsSegment("https://cdn.example.com/s0.ts", 120.0, 0, null, null, false)
            val playlist = HlsMediaPlaylist(6.0, 0, listOf(seg), endList = true, initSegmentUrl = null)
            val variant = HlsVariant("https://cdn.example.com/$height.m3u8", 2_000_000, height, "avc1", null)
            return MediaStreamServer.Session(
                id = "sess-$height",
                kind = MediaStreamServer.Kind.HLS_TS,
                sourceUrl = "https://cdn.example.com/master.m3u8",
                headers = emptyMap(),
                hls = HlsStreamer.Prepared(variant.url, playlist, variant)
            )
        }

        override suspend fun mimeTypesFor(device: DiscoveredDevice, candidates: List<String>): List<String> {
            lastMimeCandidates = candidates
            return candidates
        }
        override fun knownProtocolInfo(device: DiscoveredDevice) = "http-get:*:video/mpeg:*"
        override suspend fun cast(
            device: DiscoveredDevice,
            streamUrl: String,
            title: String,
            mimeTypes: List<String>,
            seekable: Boolean,
            subtitlesUrl: String?,
            trace: (String) -> Unit,
            onMimeSelected: (String) -> Unit
        ): DlnaController.CastResult {
            lastSeekable = seekable
            castCalls += streamUrl
            onMimeSelected(mimeTypes.first())
            return onCast(device, streamUrl)
        }

        override suspend fun getTransportInfo(device: DiscoveredDevice): DlnaController.TransportInfo? {
            transportPolls.incrementAndGet()
            return transportInfo
        }
        override suspend fun getPositionInfo(device: DiscoveredDevice) = positionInfo
        override suspend fun getVolume(device: DiscoveredDevice) = currentVolume
        override suspend fun setVolume(device: DiscoveredDevice, level: Int): Boolean {
            setVolumeCalls += level
            return true
        }
        override suspend fun getMute(device: DiscoveredDevice) = currentMuted
        override suspend fun setMute(device: DiscoveredDevice, muted: Boolean): Boolean {
            setMuteCalls += muted
            mutedDevices += device.id to muted
            return setMuteResult
        }
        override suspend fun play(device: DiscoveredDevice) = true
        override suspend fun pause(device: DiscoveredDevice) = true
        override suspend fun seek(device: DiscoveredDevice, positionMs: Long): Boolean {
            seekCalls += positionMs
            return true
        }
        override suspend fun stopRenderer(device: DiscoveredDevice): Boolean {
            stoppedDevices += device.id
            return onStopRenderer(device)
        }

        override fun ensureStreamServer(onPhoneNetworkDrop: () -> Unit, onPageRelay: () -> Unit) {
            serverStarted.incrementAndGet()
        }
        override fun cancelActiveStreams() { streamsCancelled.incrementAndGet() }
        override fun stopStreamServer() { serverStopped.incrementAndGet() }
        override fun setAllowedClient(ip: String?) { allowedClients += ip }
        override fun localIpAddress() = localIp
        override fun hasLanNetwork() = hasLan
        override fun urlFor(session: MediaStreamServer.Session): String {
            val file = when (session.kind) {
                MediaStreamServer.Kind.PROGRESSIVE -> "video.mp4"
                MediaStreamServer.Kind.LOCAL_FILE -> "video.mkv"
                MediaStreamServer.Kind.WEBSOCKET_TS -> "live.ts"
                MediaStreamServer.Kind.SCREEN_MIRROR -> "screen.ts"
                MediaStreamServer.Kind.HLS_FMP4 -> "stream.mp4"
                MediaStreamServer.Kind.HLS_TS, MediaStreamServer.Kind.CONVERTED_FILE -> "stream.ts"
            }
            return "http://${localIp ?: "127.0.0.1"}:46000/${session.id}/$file"
        }
        override fun subtitlesUrlFor(session: MediaStreamServer.Session): String? = null
        override fun setContentType(session: MediaStreamServer.Session, mimeType: String) {}
        override fun seekHls(session: MediaStreamServer.Session, targetSec: Double): MediaStreamServer.Session {
            seekHlsCalls += targetSec
            onSeekHls()
            return session.copy(id = "seek-${targetSec.toInt()}", startOffsetSec = targetSec)
        }
        override fun withSubtitles(session: MediaStreamServer.Session, track: Subtitles.Track?) =
            session.copy(subtitles = track)

        override fun upstreamHeaders(video: VideoUrl) = video.headers
        override fun prepareStream(
            video: VideoUrl,
            headers: Map<String, String>,
            choice: StreamChoice,
            autoCapHeight: Int?,
            report: CastReport
        ): Pair<MediaStreamServer.Session, Int?> {
            prepareChoices += (choice to autoCapHeight)
            return onPrepare(video, choice, autoCapHeight, report)
        }
        override fun probeOptions(video: VideoUrl) = probedOptions
        override fun loadSubtitles(
            video: VideoUrl,
            stream: MediaStreamServer.Session,
            headers: Map<String, String>,
            choice: StreamChoice,
            cancelled: () -> Boolean
        ): Subtitles.Track? = null
        override suspend fun freshVideo(video: VideoUrl) = onFreshVideo(video)

        val reopened = CopyOnWriteArrayList<VideoUrl>()
        var onReopen: suspend (VideoUrl) -> VideoUrl? = { null }
        override suspend fun reopenPage(video: VideoUrl): VideoUrl? { reopened += video; return onReopen(video) }
        override fun savedChoiceFor(device: DiscoveredDevice?, video: VideoUrl) = savedChoice
        override fun rememberTv(locationUrl: String) { rememberedTvs += locationUrl }
        override fun rememberChoice(device: DiscoveredDevice, video: VideoUrl?, choice: StreamChoice) {
            rememberedChoices += video?.url to choice
        }
        override fun resumeAtFor(video: VideoUrl) = resumeAtValue
        override fun recordHistory(video: VideoUrl, title: String, deviceName: String, resetProgress: Boolean) {
            recordedHistory += Triple(video, title, resetProgress)
        }
        override fun updateHistoryProgress(pageUrl: String?, streamUrl: String, positionMs: Long, durationMs: Long) {
            progressUpdates += (positionMs to durationMs)
        }
        @Volatile var autoNext = true
        override fun autoNextEpisode() = autoNext
        override fun nextFromQueue(): VideoUrl? = if (queue.isNotEmpty()) queue.removeAt(0) else null
        override fun takeFromQueue(video: VideoUrl): VideoUrl? {
            val idx = queue.indexOfFirst { it.url == video.url && it.pageUrl == video.pageUrl }
            return if (idx >= 0) queue.removeAt(idx) else null
        }
        override fun prependToQueue(video: VideoUrl) {
            queue.removeAll { it.url == video.url && it.pageUrl == video.pageUrl }
            queue.add(0, video)
        }

        override fun stopPlaybackService() { playbackServiceStopped.incrementAndGet() }
        override fun showMessage(message: String) { messages += message }
        override fun openReport(device: DiscoveredDevice, video: VideoUrl): CastReport {
            currentReport?.finish(CastReport.REPLACED)
            return CastReport(device, video) { now.get() }.also { currentReport = it }
        }
        override fun activeReport() = currentReport
        override fun closeReport(report: CastReport, result: String): String {
            report.finish(result)
            return report.toText(listOf("Celular: Test"))
        }
        override fun nowMs() = now.get()
        override fun isInteractive() = interactive
        override fun isPowerSaveMode() = powerSave
        override fun stopScreenMirror() { screenMirrorStopped.incrementAndGet() }
    }

    private fun newEngine(
        env: FakeCastEnvironment,
        config: EngineConfig = EngineConfig(
            ioDispatcher = Dispatchers.Default,
            pollIntervalMs = 20L,
            volumePollEvery = 2,
            volumeHoldMs = 150L,
            seekDebounceMs = 60L,
            choiceDebounceMs = 60L,
            resumeRewindMs = 3_000L,
            wifiSettleMs = 10L,
            wifiWaitMs = 80L,
            wifiPollStepMs = 10L,
            seekWhenPlayingAttempts = 15,
            seekWhenPlayingIntervalMs = 10L,
            progressSaveEvery = 2,
            naturalEndMs = 30_000L
        )
    ): CastSessionEngine {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { activeScopes += it }
        return CastSessionEngine(env, scope, config)
    }

    @Test
    fun `cast DASH exitoso recuerda TV habilita canRetry en fallos de red y DRM deja canRetry en false`() = runBlocking {
        val okEnv = FakeCastEnvironment()
        val okEngine = newEngine(okEnv)
        val dash = VideoUrl("https://cdn.example.com/manifest.mpd", StreamType.DASH, title = "MPD")

        okEngine.castTo(testDevice(), dash)
        awaitUntil { okEnv.progressUpdates.isNotEmpty() }

        assertEquals(1, okEnv.castCalls.size)
        assertTrue(okEngine.sessionState.value.isCasting)

        // Un fallo temporal de conexión en DASH sí permite reintentar
        val retryEnv = FakeCastEnvironment().apply {
            onCast = { _, _ -> DlnaController.CastResult.Failed("El TV cortó la conexión") }
        }
        val retryEngine = newEngine(retryEnv)
        retryEngine.castTo(testDevice(), dash)
        assertFalse(retryEngine.sessionState.value.isCasting)
        assertTrue(retryEngine.failure.value!!.canRetry)

        // El rechazo por DRM no admite reintento
        val drmEnv = FakeCastEnvironment().apply {
            onPrepare = { _, _, _, _ -> throw java.io.IOException("el video está protegido con DRM y no se puede enviar al TV") }
        }
        val drmEngine = newEngine(drmEnv)
        drmEngine.castTo(testDevice(), dash)
        assertFalse(drmEngine.sessionState.value.isCasting)
        assertNotNull(drmEngine.failure.value)
        assertFalse(drmEngine.failure.value!!.canRetry)
    }

    @Test
    fun `cast HLS exitoso configura allowedClient recuerda TV registra historial suma offset y guarda progreso`() = runBlocking {
        val env = FakeCastEnvironment().apply {
            resumeAtValue = 30_000L
            currentVolume = 33
            positionInfo = DlnaController.PositionInfo(15_000L, 120_000L, "http://192.168.1.10:46000/s/stream.ts")
        }
        val engine = newEngine(env)
        val device = testDevice()
        val video = VideoUrl("https://cdn.example.com/master.m3u8", StreamType.HLS, title = "Final")

        engine.castTo(device, video)

        awaitUntil { env.progressUpdates.isNotEmpty() && engine.sessionState.value.volume == 33 }

        assertEquals("192.168.1.50", env.allowedClients.firstOrNull { it != null })
        assertEquals(listOf(device.locationUrl), env.rememberedTvs)
        assertEquals(1, env.recordedHistory.size)
        assertEquals(30_000L, engine.sessionState.value.resumedFromMs)
        assertEquals(45_000L, engine.sessionState.value.positionMs)
        assertEquals(120_000L, engine.sessionState.value.durationMs)
        assertEquals(33, engine.sessionState.value.volume)
        assertEquals(45_000L to 120_000L, env.progressUpdates.first())
    }

    @Test
    fun `carrera entre stop y castTo respeta generaciones y no apaga el servidor del cast nuevo`() = runBlocking {
        // Caso A: stop() mientras cast 1 prepara el stream impide que cast 1 siga
        val envA = FakeCastEnvironment()
        val enteredPrepare = CompletableDeferred<Unit>()
        val releasePrepare = CompletableDeferred<Unit>()
        envA.onPrepare = { _, _, _, _ ->
            enteredPrepare.complete(Unit)
            runBlocking { releasePrepare.await() }
            hlsSession() to 1080
        }
        val engineA = newEngine(envA)
        val cast1Job = activeScopes.last().launch {
            engineA.castTo(testDevice(), VideoUrl("https://cdn/a.m3u8", StreamType.HLS, title = "Uno"))
        }
        enteredPrepare.await()
        engineA.stop()
        releasePrepare.complete(Unit)
        cast1Job.join()
        assertFalse(engineA.sessionState.value.isCasting)
        assertTrue(envA.castCalls.isEmpty())

        // Caso B: stopRenderer() lento del stop anterior no apaga el servidor de cast 2
        val envB = FakeCastEnvironment()
        val stopEntered = CompletableDeferred<Unit>()
        val releaseStop = CompletableDeferred<Unit>()
        envB.onStopRenderer = {
            stopEntered.complete(Unit)
            releaseStop.await()
            true
        }
        val engineB = newEngine(envB)
        val v1 = VideoUrl("https://cdn/1.m3u8", StreamType.HLS, title = "Uno")
        val v2 = VideoUrl("https://cdn/2.m3u8", StreamType.HLS, title = "Dos")
        engineB.castTo(testDevice(), v1)
        assertTrue(engineB.sessionState.value.isCasting)

        engineB.stop()
        stopEntered.await()
        val stoppedBeforeCast2 = envB.serverStopped.get()

        engineB.castTo(testDevice(), v2)
        assertTrue(engineB.sessionState.value.isCasting)
        assertEquals("Dos", engineB.sessionState.value.videoTitle)

        releaseStop.complete(Unit)
        delay(50)
        assertTrue(engineB.sessionState.value.isCasting)
        assertEquals(stoppedBeforeCast2, envB.serverStopped.get())
    }

    @Test
    fun `skip acumulado con debounce actualiza UI al instante y manda un unico salto al TV`() = runBlocking {
        val env = FakeCastEnvironment().apply {
            positionInfo = DlnaController.PositionInfo(10_000L, 120_000L, "http://192.168.1.10:46000/s/stream.ts")
        }
        val engine = newEngine(env)
        engine.castTo(testDevice(), VideoUrl("https://cdn/v.m3u8", StreamType.HLS))
        awaitUntil { engine.sessionState.value.positionMs == 10_000L }

        engine.skip(10_000L)
        engine.skip(10_000L)
        engine.skip(10_000L)

        // La UI refleja de inmediato +30s antes de vencer el debounce
        assertEquals(40_000L, engine.sessionState.value.positionMs)
        assertTrue(env.seekHlsCalls.isEmpty())

        awaitUntil { env.seekHlsCalls.isNotEmpty() }
        delay(100)
        assertEquals(listOf(40.0), env.seekHlsCalls)
        assertEquals(2, env.castCalls.size)
    }

    @Test
    fun `retryLastCast tras fallo reintenta con los mismos parametros y limpia failure`() = runBlocking {
        val attempt = AtomicInteger(0)
        val env = FakeCastEnvironment().apply {
            onCast = { _, _ ->
                if (attempt.incrementAndGet() == 1) DlnaController.CastResult.Failed("El TV rechazó el video")
                else DlnaController.CastResult.Ok
            }
        }
        val engine = newEngine(env)
        val device = testDevice()
        val video = VideoUrl("https://cdn/v.m3u8", StreamType.HLS, title = "Peli")
        val choice = StreamChoice(maxHeight = 720, audioKey = "es")

        engine.castTo(device, video, choice)
        val failure = engine.failure.value
        assertNotNull(failure)
        assertTrue(failure!!.canRetry)

        engine.retryLastCast()
        awaitUntil { engine.sessionState.value.isCasting && env.castCalls.size == 2 }

        assertNull(engine.failure.value)
        assertEquals(choice, env.prepareChoices[1].first)
    }

    @Test
    fun `fin natural cerca del final guarda progreso al 100 y avanza al proximo de la cola`() = runBlocking {
        val env = FakeCastEnvironment().apply {
            positionInfo = DlnaController.PositionInfo(110_000L, 120_000L, "http://192.168.1.10:46000/s/stream.ts")
            queue += VideoUrl("https://cdn/ep2.m3u8", StreamType.HLS, pageUrl = "https://site/ep2", title = "Episodio 2")
            onFreshVideo = { it.copy(url = "https://cdn/ep2-fresh.m3u8") }
        }
        val engine = newEngine(
            env,
            EngineConfig(
                ioDispatcher = Dispatchers.Default,
                pollIntervalMs = 15L,
                naturalEndMs = 30_000L,
                watcherFactory = { PlaybackWatcher(stoppedAfterMs = 20L) }
            )
        )
        engine.castTo(testDevice(), VideoUrl("https://cdn/ep1.m3u8", StreamType.HLS, title = "Episodio 1"))
        awaitUntil { engine.sessionState.value.positionMs == 110_000L }

        env.transportInfo = DlnaController.TransportInfo("STOPPED", "OK")
        awaitUntil {
            val idx = env.now.addAndGet(30L)
            idx > 0 && env.castCalls.size >= 2
        }

        assertTrue(env.progressUpdates.any { it.first == 120_000L && it.second == 120_000L })
        assertEquals("Episodio 2", engine.sessionState.value.videoTitle)
        assertTrue(engine.sessionState.value.isCasting)
    }

    @Test
    fun `stallDetector en automatico baja un escalon y en calidad fija no degrada`() = runBlocking {
        val env = FakeCastEnvironment().apply {
            probedOptions = StreamOptions(heights = listOf(1080, 720, 480, 360))
            positionInfo = DlnaController.PositionInfo(15_000L, 120_000L, "http://192.168.1.10:46000/s/stream.ts")
        }
        val engine = newEngine(
            env,
            EngineConfig(
                ioDispatcher = Dispatchers.Default,
                pollIntervalMs = 15L,
                stallDetectorFactory = { StallDetector(stallMs = 40L, longStallMs = 60L, stallsToAct = 2) }
            )
        )
        val device = testDevice()
        val video = VideoUrl("https://cdn/v.m3u8", StreamType.HLS, title = "Stream")
        engine.castTo(device, video, StreamChoice(maxHeight = null))

        // Dos lecturas con avance marcan sawProgress; luego se congela en 20_000L mientras corre el reloj virtual
        awaitUntil { engine.sessionState.value.positionMs == 15_000L }
        env.positionInfo = DlnaController.PositionInfo(20_000L, 120_000L, "http://192.168.1.10:46000/s/stream.ts")
        awaitUntil { engine.sessionState.value.positionMs == 20_000L }

        awaitUntil {
            env.now.addAndGet(25L)
            env.prepareChoices.size >= 2
        }
        assertEquals(StreamChoice() to 720, env.prepareChoices[1])
        assertTrue(env.messages.any { "720p" in it })

        // Ahora con calidad fija no debe degradar aunque siga congelado
        val fixedEnv = FakeCastEnvironment().apply {
            probedOptions = StreamOptions(heights = listOf(1080, 720, 480, 360))
            positionInfo = DlnaController.PositionInfo(15_000L, 120_000L, "http://192.168.1.10:46000/s/stream.ts")
        }
        val fixedEngine = newEngine(
            fixedEnv,
            EngineConfig(
                ioDispatcher = Dispatchers.Default,
                pollIntervalMs = 15L,
                stallDetectorFactory = { StallDetector(stallMs = 30L, longStallMs = 40L, stallsToAct = 1) }
            )
        )
        fixedEngine.castTo(device, video, StreamChoice(maxHeight = 720))
        awaitUntil { fixedEngine.sessionState.value.positionMs == 15_000L }
        fixedEnv.positionInfo = DlnaController.PositionInfo(20_000L, 120_000L, "http://192.168.1.10:46000/s/stream.ts")
        awaitUntil { fixedEngine.sessionState.value.positionMs == 20_000L }
        repeat(6) {
            fixedEnv.now.addAndGet(30L)
            delay(20)
        }
        assertEquals(1, fixedEnv.prepareChoices.size)
    }

    @Test
    fun `onPhoneNetworkDrop rebobina espera WiFi y retoma HLS y MP4`() = runBlocking {
        // HLS
        val hlsEnv = FakeCastEnvironment().apply {
            positionInfo = DlnaController.PositionInfo(20_000L, 120_000L, "http://192.168.1.10:46000/s/stream.ts")
        }
        val hlsEngine = newEngine(hlsEnv)
        hlsEngine.castTo(testDevice(), VideoUrl("https://cdn/v.m3u8", StreamType.HLS))
        awaitUntil { hlsEnv.sessionStateActiveOrPolled(hlsEngine, 20_000L) }

        hlsEnv.hasLan = false
        hlsEngine.onPhoneNetworkDrop()
        delay(60)
        assertEquals("sin Wi-Fi no se reenvía", 1, hlsEnv.castCalls.size)
        hlsEnv.hasLan = true
        awaitUntil { hlsEnv.seekHlsCalls.isNotEmpty() && hlsEnv.castCalls.size == 2 }
        assertEquals(listOf(17.0), hlsEnv.seekHlsCalls)

        // MP4: reenvía archivo y ejecuta seek al volver a PLAYING
        val mp4Env = FakeCastEnvironment().apply {
            onPrepare = { _, _, _, _ -> mp4Session() to null }
            positionInfo = DlnaController.PositionInfo(25_000L, 120_000L, "http://192.168.1.10:46000/s/video.mp4")
        }
        val mp4Engine = newEngine(mp4Env)
        mp4Engine.castTo(testDevice(), VideoUrl("https://cdn/v.mp4", StreamType.MP4))
        awaitUntil { mp4Engine.sessionState.value.positionMs == 25_000L }

        mp4Engine.onPhoneNetworkDrop()
        awaitUntil { mp4Env.castCalls.size == 2 && mp4Env.seekCalls.contains(22_000L) }
    }

    @Test
    fun `setVolume actualiza UI de inmediato envia al TV y el polling respeta volumeHoldMs`() = runBlocking {
        val env = FakeCastEnvironment().apply { currentVolume = 15 }
        val engine = newEngine(env)
        engine.castTo(testDevice(), VideoUrl("https://cdn/v.m3u8", StreamType.HLS))
        awaitUntil { engine.sessionState.value.volume == 15 }

        engine.setVolume(65)
        assertEquals(65, engine.sessionState.value.volume)
        awaitUntil { 65 in env.setVolumeCalls }

        // Mientras no venza volumeHoldMs (150ms virtuales), el TV diciendo 40 no pisa el 65 elegido
        env.currentVolume = 40
        env.now.addAndGet(50L)
        delay(60)
        assertEquals(65, engine.sessionState.value.volume)

        // Al vencer volumeHoldMs, el polling sincroniza el volumen real del TV
        env.now.addAndGet(200L)
        awaitUntil { engine.sessionState.value.volume == 40 }
    }

    @Test
    fun `castTo concurrente serializa commandMutex y el cast viejo aborta sin mandar SOAP al TV`() = runBlocking {
        val env = FakeCastEnvironment()
        val enteredPrepare = CompletableDeferred<Unit>()
        val releasePrepare = CompletableDeferred<Unit>()
        val prepareCalls = AtomicInteger(0)
        env.onPrepare = { _, _, _, _ ->
            if (prepareCalls.incrementAndGet() == 1) {
                enteredPrepare.complete(Unit)
                runBlocking { releasePrepare.await() }
                hlsSession(height = 1080) to 1080
            } else {
                hlsSession(height = 720) to 720
            }
        }
        val engine = newEngine(env)
        val cast1 = activeScopes.last().launch {
            engine.castTo(testDevice("TV 1"), VideoUrl("https://cdn/1.m3u8", StreamType.HLS, title = "Uno"))
        }
        enteredPrepare.await()

        val cast2 = activeScopes.last().launch {
            engine.castTo(testDevice("TV 2"), VideoUrl("https://cdn/2.m3u8", StreamType.HLS, title = "Dos"))
        }
        delay(40)
        releasePrepare.complete(Unit)
        cast1.join()
        cast2.join()

        assertEquals(1, env.castCalls.size)
        assertTrue(env.castCalls.single().contains("sess-720"))
        assertEquals("Dos", engine.sessionState.value.videoTitle)
        assertTrue(engine.sessionState.value.isCasting)
    }

    @Test
    fun `pollOnce en STOPPED con RelTime cero conserva posicion previa guarda progreso 100 y avanza cola`() = runBlocking {
        val env = FakeCastEnvironment().apply {
            positionInfo = DlnaController.PositionInfo(110_000L, 120_000L, "http://192.168.1.10:46000/s/stream.ts")
            queue += VideoUrl("https://cdn/ep2.m3u8", StreamType.HLS, title = "Ep 2")
        }
        val engine = newEngine(
            env,
            EngineConfig(
                ioDispatcher = Dispatchers.Default,
                pollIntervalMs = 15L,
                naturalEndMs = 30_000L,
                watcherFactory = { PlaybackWatcher(stoppedAfterMs = 20L) }
            )
        )
        engine.castTo(testDevice(), VideoUrl("https://cdn/ep1.m3u8", StreamType.HLS, title = "Ep 1"))
        awaitUntil { engine.sessionState.value.positionMs == 110_000L }

        // El TV reinicia RelTime a 0 al pasar a STOPPED al final natural
        env.positionInfo = DlnaController.PositionInfo(0L, 120_000L, "http://192.168.1.10:46000/s/stream.ts")
        env.transportInfo = DlnaController.TransportInfo("STOPPED", "OK")
        awaitUntil {
            env.now.addAndGet(30L)
            env.castCalls.size >= 2
        }

        assertTrue(env.progressUpdates.any { it.first == 120_000L && it.second == 120_000L })
        assertEquals("Ep 2", engine.sessionState.value.videoTitle)
    }

    @Test
    fun `watcher se reinicia despues de cast lento sin disparar LOST en el primer poll nulo`() = runBlocking {
        val env = FakeCastEnvironment().apply {
            onCast = { _, _ ->
                now.addAndGet(200L)
                DlnaController.CastResult.Ok
            }
            transportInfo = null
        }
        val engine = newEngine(
            env,
            EngineConfig(
                ioDispatcher = Dispatchers.Default,
                pollIntervalMs = 15L,
                watcherFactory = { PlaybackWatcher(lostAfterMs = 80L) }
            )
        )
        // El primero anda; el segundo es el lento, y el vigilante no puede arrastrar los tiempos del anterior
        env.transportInfo = DlnaController.TransportInfo("PLAYING", "OK")
        engine.castTo(testDevice(), VideoUrl("https://cdn/v.m3u8", StreamType.HLS))
        awaitUntil { engine.sessionState.value.isPlaying }
        env.transportInfo = null
        engine.castTo(testDevice(), VideoUrl("https://cdn/w.m3u8", StreamType.HLS))
        delay(60)
        assertNull(engine.failure.value)
        assertTrue(engine.sessionState.value.isCasting)
    }

    @Test
    fun `fallo TV_LOCKED al cambiar calidad cierra informe con castFailed y diagnostico El TV quedo trabado`() = runBlocking {
        val lockedMsg = DlnaController.describeFailure(
            DlnaController.SoapResponse(500, "<errorCode>705</errorCode><errorDescription>Transport locked</errorDescription>")
        )
        val castCount = AtomicInteger(0)
        val env = FakeCastEnvironment().apply {
            probedOptions = StreamOptions(heights = listOf(1080, 720))
            onCast = { _, _ ->
                if (castCount.incrementAndGet() == 1) DlnaController.CastResult.Ok
                else DlnaController.CastResult.Failed(lockedMsg)
            }
        }
        val engine = newEngine(env)
        engine.castTo(testDevice(), VideoUrl("https://cdn/v.m3u8", StreamType.HLS, title = "Peli"), StreamChoice(maxHeight = 1080))
        awaitUntil { engine.sessionState.value.isCasting }

        engine.changeChoice(StreamChoice(maxHeight = 720))
        awaitUntil { engine.failure.value != null }

        assertEquals("El TV quedó trabado", env.currentReport?.diagnose()?.title)
    }

    @Test
    fun `stop durante freshVideo en playNext aborta la reproduccion del siguiente episodio`() = runBlocking {
        val enteredFresh = CompletableDeferred<Unit>()
        val releaseFresh = CompletableDeferred<Unit>()
        val env = FakeCastEnvironment().apply {
            positionInfo = DlnaController.PositionInfo(110_000L, 120_000L, "http://192.168.1.10:46000/s/stream.ts")
            queue += VideoUrl("https://cdn/ep2.m3u8", StreamType.HLS, pageUrl = "https://site/ep2", title = "Ep 2")
            onFreshVideo = { v ->
                enteredFresh.complete(Unit)
                releaseFresh.await()
                v
            }
        }
        val engine = newEngine(
            env,
            EngineConfig(
                ioDispatcher = Dispatchers.Default,
                pollIntervalMs = 15L,
                naturalEndMs = 30_000L,
                watcherFactory = { PlaybackWatcher(stoppedAfterMs = 20L) }
            )
        )
        engine.castTo(testDevice(), VideoUrl("https://cdn/ep1.m3u8", StreamType.HLS, title = "Ep 1"))
        awaitUntil { engine.sessionState.value.positionMs == 110_000L }

        env.transportInfo = DlnaController.TransportInfo("STOPPED", "OK")
        awaitUntil {
            env.now.addAndGet(30L)
            enteredFresh.isCompleted
        }
        enteredFresh.await()
        engine.stop()
        releaseFresh.complete(Unit)
        delay(60)

        assertEquals(1, env.castCalls.size)
        assertFalse(engine.sessionState.value.isCasting)
    }

    @Test
    fun `seekTo seguido de onPhoneNetworkDrop no deja seekInProgress trabado`() = runBlocking {
        val env = FakeCastEnvironment().apply {
            positionInfo = DlnaController.PositionInfo(25_000L, 120_000L, "http://192.168.1.10:46000/s/stream.ts")
            queue += VideoUrl("https://cdn/ep2.m3u8", StreamType.HLS, title = "Ep 2")
        }
        val engine = newEngine(
            env,
            EngineConfig(
                ioDispatcher = Dispatchers.Default,
                pollIntervalMs = 15L,
                seekDebounceMs = 80L,
                naturalEndMs = 30_000L,
                wifiSettleMs = 10L,
                watcherFactory = { PlaybackWatcher(stoppedAfterMs = 20L) }
            )
        )
        engine.castTo(testDevice(), VideoUrl("https://cdn/ep1.m3u8", StreamType.HLS, title = "Ep 1"))
        awaitUntil { engine.sessionState.value.positionMs == 25_000L }

        engine.seekTo(50_000L, debounceMs = 80L)
        engine.onPhoneNetworkDrop()
        awaitUntil { env.castCalls.size >= 2 }

        // Si seekInProgress quedara en true, el fin natural al final del video nunca avanzaría la cola
        env.positionInfo = DlnaController.PositionInfo(115_000L, 120_000L, "http://192.168.1.10:46000/s/stream.ts")
        awaitUntil { engine.sessionState.value.positionMs >= 115_000L }
        env.transportInfo = DlnaController.TransportInfo("STOPPED", "OK")
        awaitUntil {
            env.now.addAndGet(30L)
            env.castCalls.size >= 3
        }
        assertEquals("Ep 2", engine.sessionState.value.videoTitle)
    }

    @Test
    fun `restartFromBeginning cancela seekWhenPlaying pendiente de MP4`() = runBlocking {
        val castCount = AtomicInteger(0)
        val env = FakeCastEnvironment().apply {
            onPrepare = { _, _, _, _ -> mp4Session() to null }
            positionInfo = DlnaController.PositionInfo(40_000L, 120_000L, "http://192.168.1.10:46000/s/video.mp4")
            onCast = { _, _ ->
                if (castCount.incrementAndGet() == 2) {
                    transportInfo = DlnaController.TransportInfo("TRANSITIONING", "OK")
                }
                DlnaController.CastResult.Ok
            }
        }
        val engine = newEngine(env)
        engine.castTo(testDevice(), VideoUrl("https://cdn/v.mp4", StreamType.MP4))
        awaitUntil { engine.sessionState.value.positionMs == 40_000L }

        engine.onPhoneNetworkDrop()
        awaitUntil { env.castCalls.size == 2 }

        // Mientras el MP4 sigue en TRANSITIONING (seekWhenPlaying pendiente a 37_000L), el usuario reinicia
        engine.restartFromBeginning()
        env.transportInfo = DlnaController.TransportInfo("PLAYING", "OK")
        awaitUntil { env.seekCalls.contains(0L) }
        delay(50)

        assertEquals(listOf(0L), env.seekCalls)
    }

    @Test
    fun `changeChoice con la misma eleccion y sin degradacion automatica no reenvia el stream`() = runBlocking {
        val env = FakeCastEnvironment().apply {
            probedOptions = StreamOptions(heights = listOf(1080, 720))
        }
        val engine = newEngine(env)
        engine.castTo(testDevice(), VideoUrl("https://cdn/v.m3u8", StreamType.HLS), StreamChoice(maxHeight = 1080))
        awaitUntil { engine.sessionState.value.isCasting }

        engine.changeChoice(StreamChoice(maxHeight = 1080))
        delay(100)
        assertEquals(1, env.castCalls.size)
        assertEquals(1, env.prepareChoices.size)

        engine.changeChoice(StreamChoice(maxHeight = 720))
        awaitUntil { env.castCalls.size == 2 }
        assertEquals(listOf(StreamChoice(maxHeight = 720)), env.rememberedChoices.map { it.second })
    }

    @Test
    fun `startCast consecutivo invalida la generacion anterior y evita falso fallo`() = runBlocking {
        val enteredCast1 = CompletableDeferred<Unit>()
        val releaseCast1 = CompletableDeferred<DlnaController.CastResult>()
        val castsStarted = AtomicInteger(0)
        val env = FakeCastEnvironment().apply {
            onCast = { _, _ ->
                if (castsStarted.incrementAndGet() == 1) {
                    enteredCast1.complete(Unit)
                    releaseCast1.await()
                } else {
                    DlnaController.CastResult.Ok
                }
            }
        }
        val engine = newEngine(env)
        val device = testDevice()

        engine.startCast(device, VideoUrl("https://cdn/1.m3u8", StreamType.HLS, title = "Video 1"))
        enteredCast1.await()

        engine.startCast(device, VideoUrl("https://cdn/2.m3u8", StreamType.HLS, title = "Video 2"))
        releaseCast1.complete(DlnaController.CastResult.Failed("fallo viejo"))

        awaitUntil { engine.sessionState.value.isCasting && engine.sessionState.value.videoTitle == "Video 2" }
        delay(50)

        assertTrue(engine.sessionState.value.isCasting)
        assertEquals("Video 2", engine.sessionState.value.videoTitle)
        assertNull(engine.failure.value)
        assertEquals(0, env.serverStopped.get())
    }

    @Test
    fun `un salto que falla avisa en vez de cerrar la app`() = runBlocking {
        val env = FakeCastEnvironment().apply { onSeekHls = { throw java.io.IOException("venció el enlace") } }
        val engine = newEngine(env)
        engine.castTo(testDevice(), VideoUrl("https://cdn/v.m3u8", StreamType.HLS, title = "V"))
        awaitUntil { env.castCalls.size == 1 && engine.sessionState.value.canSeek }
        engine.seekTo(40_000L)
        awaitUntil { !engine.sessionState.value.isCasting }
        assertTrue(engine.sessionState.value.error.orEmpty().contains("venció el enlace"))
    }

    @Test
    fun `saltar justo despues de cambiar la calidad no pierde el cambio`() = runBlocking {
        val env = FakeCastEnvironment()
        val engine = newEngine(env, EngineConfig(ioDispatcher = Dispatchers.Default, pollIntervalMs = 15L, choiceDebounceMs = 150L))
        engine.castTo(testDevice(), VideoUrl("https://cdn/v.m3u8", StreamType.HLS, title = "V"))
        awaitUntil { env.castCalls.size == 1 && engine.sessionState.value.canSeek }
        engine.changeChoice(StreamChoice(maxHeight = 480))
        engine.seekTo(40_000L)
        awaitUntil { env.castCalls.size == 2 }
        assertEquals(480, env.prepareChoices.last().first.maxHeight)
        assertEquals(40.0, env.seekHlsCalls.last(), 0.01)
    }

    @Test
    fun `detener mientras se busca el siguiente para la tele y le devuelve el sonido`() = runBlocking {
        val env = FakeCastEnvironment().apply { queue += VideoUrl("https://cdn/2.m3u8", StreamType.HLS, title = "Dos") }
        val engine = newEngine(env)
        engine.castTo(testDevice(), VideoUrl("https://cdn/1.m3u8", StreamType.HLS, title = "Uno"))
        engine.setMuted(true, forPhoneAudio = true)
        awaitUntil { env.setMuteCalls.lastOrNull() == true }
        env.onFreshVideo = { kotlinx.coroutines.awaitCancellation() }
        engine.playNext()
        engine.stop()
        awaitUntil { env.stoppedDevices.isNotEmpty() }
        assertEquals("tv-1" to false, env.mutedDevices.last())
    }

    @Test
    fun `duplicar la pantalla devuelve el sonido y no calla la tele nueva`() = runBlocking {
        val env = FakeCastEnvironment()
        val engine = newEngine(env)
        engine.castTo(testDevice(), VideoUrl("https://cdn/v.m3u8", StreamType.HLS, title = "V"))
        engine.setMuted(true, forPhoneAudio = true)
        awaitUntil { env.mutedDevices.size == 1 }
        engine.startScreenMirror(testDevice().copy(id = "tv-2"), "Pantalla", 720) { ScreenMirrorHub() }
        awaitUntil { env.castCalls.size == 2 }
        delay(60)
        assertEquals(listOf("tv-1" to true, "tv-1" to false), env.mutedDevices.toList())
    }

    @Test
    fun `volver atras mientras se busca el siguiente lo deja en la cola`() = runBlocking {
        val dos = VideoUrl("https://cdn/2.m3u8", StreamType.HLS, title = "Dos")
        val tres = VideoUrl("https://cdn/3.m3u8", StreamType.HLS, title = "Tres")
        val env = FakeCastEnvironment().apply { queue += listOf(dos, tres) }
        val engine = newEngine(env)
        engine.castTo(testDevice(), VideoUrl("https://cdn/1.m3u8", StreamType.HLS, title = "Uno"))
        awaitUntil { env.castCalls.size == 1 }
        env.onFreshVideo = { if (it.title == "Dos") kotlinx.coroutines.awaitCancellation() else it }
        engine.playNext()
        engine.playPrevious()
        awaitUntil { env.castCalls.size == 2 }
        assertEquals("Uno", engine.sessionState.value.videoTitle)
        assertEquals(listOf("Dos", "Tres"), env.queue.map { it.title })
    }

    @Test
    fun `al cambiar de tele el sonido vuelve a la anterior y se calla la nueva`() = runBlocking {
        val env = FakeCastEnvironment()
        val engine = newEngine(env)
        val video = VideoUrl("https://cdn/v.m3u8", StreamType.HLS, title = "V")
        engine.castTo(testDevice(), video)
        engine.setMuted(true, forPhoneAudio = true)
        awaitUntil { env.mutedDevices.size == 1 }
        engine.startCast(testDevice().copy(id = "tv-2"), video)
        awaitUntil { env.mutedDevices.size == 3 }
        assertEquals(setOf("tv-1" to false, "tv-2" to true), env.mutedDevices.drop(1).toSet())
    }

    @Test
    fun `al terminar, la tele recupera el sonido que se le saco para escuchar en el celular`() = runBlocking {
        val env = FakeCastEnvironment().apply { currentVolume = 40 }
        val engine = newEngine(env)
        suspend fun cast() {
            engine.castTo(testDevice(), VideoUrl("https://cdn/v.m3u8", StreamType.HLS, title = "V"))
            awaitUntil { engine.sessionState.value.volume == 40 }
        }

        cast()
        engine.setMuted(true, forPhoneAudio = true)
        awaitUntil { env.setMuteCalls.lastOrNull() == true }
        engine.stop()
        awaitUntil { env.setMuteCalls.lastOrNull() == false }

        // La que silenció la persona queda como la dejó
        env.setMuteCalls.clear()
        cast()
        engine.setMuted(true)
        awaitUntil { env.setMuteCalls.lastOrNull() == true }
        engine.stop()
        delay(200)
        assertEquals(listOf(true), env.setMuteCalls.toList())

        // Una tele que no acepta el mudo recupera el volumen que tenía
        env.setMuteResult = false
        cast()
        engine.setMuted(true, forPhoneAudio = true)
        awaitUntil { env.setVolumeCalls.lastOrNull() == 0 }
        engine.stop()
        awaitUntil { env.setVolumeCalls.lastOrNull() == 40 }
    }

    @Test
    fun `toggleMute usa SetMute cuando el TV acepta y cae a volumen 0 si rechaza`() = runBlocking {
        val env = FakeCastEnvironment().apply {
            currentVolume = 40
            setMuteResult = true
        }
        val engine = newEngine(env)
        engine.castTo(testDevice(), VideoUrl("https://cdn/v.m3u8", StreamType.HLS, title = "V"))
        awaitUntil { engine.sessionState.value.volume == 40 }

        engine.toggleMute()
        awaitUntil { env.setMuteCalls.contains(true) }
        assertTrue(engine.sessionState.value.isMuted)
        assertTrue(env.setVolumeCalls.isEmpty())

        engine.toggleMute()
        awaitUntil { env.setMuteCalls.contains(false) }
        assertFalse(engine.sessionState.value.isMuted)

        // TV rechaza SetMute: guarda 40, baja a 0 y luego restaura 40 sin ser pisado por getMute
        env.setMuteResult = false
        env.currentMuted = false
        engine.toggleMute()
        awaitUntil { env.setVolumeCalls.contains(0) }
        assertTrue(engine.sessionState.value.isMuted)
        assertEquals(0, engine.sessionState.value.volume)
        delay(200) // > volumeHoldMs: sigue mudo en fallback
        assertTrue(engine.sessionState.value.isMuted)

        engine.toggleMute()
        awaitUntil { env.setVolumeCalls.lastOrNull() == 40 }
        assertFalse(engine.sessionState.value.isMuted)
        assertEquals(40, engine.sessionState.value.volume)
    }

    @Test
    fun `sleepTimer por duracion sobrevive playNext y luego detiene y sleepAfterCurrent frena al terminar`() = runBlocking {
        val ep2 = VideoUrl("https://cdn/ep2.m3u8", StreamType.HLS, title = "Ep 2")
        val env = FakeCastEnvironment().apply {
            queue += ep2
        }
        val engine = newEngine(env)
        engine.castTo(testDevice(), VideoUrl("https://cdn/ep1.m3u8", StreamType.HLS, title = "Ep 1"))

        engine.setSleepTimerMs(180L)
        val timer = engine.sessionState.value.sleepTimer
        assertEquals(180L, timer?.durationMs)

        // Sobrevive a playNext
        engine.playNext()
        awaitUntil { engine.sessionState.value.videoTitle == "Ep 2" }
        assertEquals(timer, engine.sessionState.value.sleepTimer)

        awaitUntil(timeoutMs = 1_500L) { !engine.sessionState.value.isCasting }
        assertNull(engine.sessionState.value.sleepTimer)
        assertTrue(env.messages.any { "Temporizador cumplido" in it })

        // sleepAfterCurrent detiene al terminar el video sin consumir el próximo de la cola
        val ep3 = VideoUrl("https://cdn/ep3.m3u8", StreamType.HLS, title = "Ep 3")
        env.queue.clear()
        env.queue += ep3
        val engine2 = newEngine(
            env,
            EngineConfig(
                ioDispatcher = Dispatchers.Default,
                pollIntervalMs = 15L,
                naturalEndMs = 30_000L,
                watcherFactory = { PlaybackWatcher(stoppedAfterMs = 20L) }
            )
        )
        env.positionInfo = DlnaController.PositionInfo(115_000L, 120_000L, "http://192.168.1.10:46000/s/stream.ts")
        engine2.castTo(testDevice(), VideoUrl("https://cdn/ep1.m3u8", StreamType.HLS, title = "Ep 1"))
        awaitUntil { engine2.sessionState.value.positionMs == 115_000L }

        engine2.setSleepAfterCurrentVideo()
        assertTrue(engine2.sessionState.value.sleepAfterCurrent)
        env.transportInfo = DlnaController.TransportInfo("STOPPED", "OK")
        awaitUntil(timeoutMs = 1_500L) {
            env.now.addAndGet(30L)
            !engine2.sessionState.value.isCasting
        }
        // Ep 3 sigue en la cola porque apagó al terminar el actual
        assertEquals(1, env.queue.size)
        assertEquals("Ep 3", env.queue.single().title)
        assertFalse(engine2.sessionState.value.sleepAfterCurrent)
    }

    @Test
    fun `playFromQueue reproduce el elegido y stop conserva la cola`() = runBlocking {
        val ep2 = VideoUrl("https://cdn/ep2.m3u8", StreamType.HLS, title = "Ep 2")
        val ep3 = VideoUrl("https://cdn/ep3.m3u8", StreamType.HLS, title = "Ep 3")
        val env = FakeCastEnvironment().apply {
            queue += listOf(ep2, ep3)
        }
        val engine = newEngine(env)
        engine.castTo(testDevice(), VideoUrl("https://cdn/ep1.m3u8", StreamType.HLS, title = "Ep 1"))

        engine.playFromQueue(ep3)
        awaitUntil { engine.sessionState.value.videoTitle == "Ep 3" }
        assertEquals(listOf(ep2), env.queue.toList())

        engine.stop()
        assertFalse(engine.sessionState.value.isCasting)
        // Stop no vacía la cola guardada
        assertEquals(listOf(ep2), env.queue.toList())
    }

    @Test
    fun `archivo local MKV ofrece su mime propio primero y habilita seek DLNA`() = runBlocking {
        val env = FakeCastEnvironment().apply {
            onPrepare = { video, _, _, _ ->
                MediaStreamServer.Session("loc1", MediaStreamServer.Kind.LOCAL_FILE, video.url, emptyMap(), contentType = "video/x-matroska") to null
            }
        }
        val engine = newEngine(env)
        engine.castTo(testDevice(), VideoUrl("content://media/external/video/7", StreamType.MP4, title = "Local MKV"))

        assertEquals(listOf("video/x-matroska", "video/mp4"), env.lastMimeCandidates)
        assertEquals(true, env.lastSeekable)
        assertTrue(engine.sessionState.value.canSeek)
    }

    @Test
    fun `playNext guarda el video anterior con su posicion y playPrevious lo restaura devolviendo el actual a la cola`() = runBlocking {
        val ep1 = VideoUrl("https://cdn/ep1.m3u8", StreamType.HLS, title = "Ep 1")
        val ep2 = VideoUrl("https://cdn/ep2.m3u8", StreamType.HLS, title = "Ep 2")
        val ep3 = VideoUrl("https://cdn/ep3.m3u8", StreamType.HLS, title = "Ep 3")
        val env = FakeCastEnvironment().apply {
            queue += listOf(ep2, ep3)
            positionInfo = DlnaController.PositionInfo(42_000L, 120_000L, "http://192.168.1.10:46000/s/stream.ts")
        }
        val engine = newEngine(
            env,
            EngineConfig(
                ioDispatcher = Dispatchers.Default,
                pollIntervalMs = 20L,
                previousCastTtlMs = 10_000L
            )
        )
        engine.castTo(testDevice(), ep1)
        awaitUntil { engine.sessionState.value.positionMs == 42_000L }

        engine.playNext()
        awaitUntil { !engine.sessionState.value.isBuffering && engine.sessionState.value.videoTitle == "Ep 2" }
        assertEquals("Ep 1", engine.sessionState.value.previousVideoTitle)
        assertEquals(42_000L, engine.sessionState.value.previousVideoPositionMs)
        assertNotNull(engine.sessionState.value.previousVideoExpiresAtMs)
        assertEquals(listOf(ep3), env.queue.toList())

        // Al tocar Anterior, vuelve Ep 1 desde 42_000ms (42.0s) y Ep 2 regresa primero a la cola
        env.seekHlsCalls.clear()
        engine.playPrevious()
        awaitUntil { !engine.sessionState.value.isBuffering && engine.sessionState.value.videoTitle == "Ep 1" }
        assertNull(engine.sessionState.value.previousVideoTitle)
        assertNull(engine.sessionState.value.previousVideoExpiresAtMs)
        assertEquals(listOf("Ep 2", "Ep 3"), env.queue.map { it.title })
        assertTrue(env.seekHlsCalls.any { it == 42.0 })
    }

    @Test
    fun `el recuerdo del video anterior vence al cumplirse el TTL y desaparece del estado`() = runBlocking {
        val ep1 = VideoUrl("https://cdn/ep1.m3u8", StreamType.HLS, title = "Ep 1")
        val ep2 = VideoUrl("https://cdn/ep2.m3u8", StreamType.HLS, title = "Ep 2")
        val env = FakeCastEnvironment().apply {
            queue += ep2
            positionInfo = DlnaController.PositionInfo(25_000L, 120_000L, "http://192.168.1.10:46000/s/stream.ts")
        }
        val engine = newEngine(
            env,
            EngineConfig(
                ioDispatcher = Dispatchers.Default,
                pollIntervalMs = 20L,
                previousCastTtlMs = 150L
            )
        )
        engine.castTo(testDevice(), ep1)
        awaitUntil { engine.sessionState.value.positionMs == 25_000L }

        engine.playNext()
        awaitUntil { engine.sessionState.value.videoTitle == "Ep 2" }
        assertEquals("Ep 1", engine.sessionState.value.previousVideoTitle)

        awaitUntil(timeoutMs = 1_500L) { engine.sessionState.value.previousVideoTitle == null }
        assertNull(engine.sessionState.value.previousVideoExpiresAtMs)

        // Si ya expiró, playPrevious no cambia nada
        engine.playPrevious()
        delay(50)
        assertEquals("Ep 2", engine.sessionState.value.videoTitle)
    }

    @Test
    fun `stop limpia el recuerdo del video anterior`() = runBlocking {
        val ep1 = VideoUrl("https://cdn/ep1.m3u8", StreamType.HLS, title = "Ep 1")
        val ep2 = VideoUrl("https://cdn/ep2.m3u8", StreamType.HLS, title = "Ep 2")
        val env = FakeCastEnvironment().apply { queue += ep2 }
        val engine = newEngine(
            env,
            EngineConfig(ioDispatcher = Dispatchers.Default, pollIntervalMs = 20L, previousCastTtlMs = 10_000L)
        )
        engine.castTo(testDevice(), ep1)
        engine.playNext()
        awaitUntil { engine.sessionState.value.videoTitle == "Ep 2" }
        assertEquals("Ep 1", engine.sessionState.value.previousVideoTitle)

        engine.stop()
        assertFalse(engine.sessionState.value.isCasting)
        assertNull(engine.sessionState.value.previousVideoTitle)
        assertNull(engine.sessionState.value.previousVideoExpiresAtMs)
    }

    @Test
    fun `polling se espacia con pantalla apagada o TV pausado y acelera al reproducir activo`() = runBlocking {
        val env = FakeCastEnvironment().apply {
            interactive = false
            transportInfo = DlnaController.TransportInfo("PLAYING", "OK")
        }
        val engine = newEngine(
            env,
            EngineConfig(
                ioDispatcher = Dispatchers.Default,
                pollIntervalMs = 20L,
                idlePollIntervalMs = 220L,
                volumePollEvery = 5
            )
        )
        engine.castTo(testDevice(), VideoUrl("https://cdn/v.m3u8", StreamType.HLS, title = "V"))
        awaitUntil { engine.sessionState.value.isPlaying }
        env.transportPolls.set(0)
        delay(160)
        assertTrue("Con pantalla apagada esperaba <= 1 poll en 160ms, hubo ${env.transportPolls.get()}", env.transportPolls.get() <= 1)

        // Al encender la pantalla vuelve al ritmo rápido
        env.interactive = true
        awaitUntil(timeoutMs = 1_500L) { env.transportPolls.get() >= 5 }

        // Cuando el TV entra en pausa, el próximo ciclo también baja frecuencia aunque interactive siga en true
        env.transportInfo = DlnaController.TransportInfo("PAUSED_PLAYBACK", "OK")
        awaitUntil { !engine.sessionState.value.isPlaying }
        env.transportPolls.set(0)
        delay(160)
        assertTrue("En PAUSED_PLAYBACK esperaba <= 1 poll en 160ms, hubo ${env.transportPolls.get()}", env.transportPolls.get() <= 1)
    }

    @Test
    fun `ahorro de bateria limita calidad automatica a 720p pero respeta eleccion manual`() = runBlocking {
        val env = FakeCastEnvironment().apply { powerSave = true }
        val engine = newEngine(env)

        engine.castTo(
            testDevice(),
            VideoUrl("https://cdn/auto.m3u8", StreamType.HLS, title = "Auto"),
            choice = StreamChoice(maxHeight = null)
        )
        assertEquals(720, env.prepareChoices.last().second)

        engine.castTo(
            testDevice(),
            VideoUrl("https://cdn/manual.m3u8", StreamType.HLS, title = "Manual"),
            choice = StreamChoice(maxHeight = 1080)
        )
        assertNull(env.prepareChoices.last().second)
    }

    @Test
    fun `startScreenMirror publica estado en vivo sin historial y detiene captura al parar o revocar`() = runBlocking {
        val env = FakeCastEnvironment().apply {
            positionInfo = DlnaController.PositionInfo(0L, 0L, "http://192.168.1.10:46000/mirror/screen.ts")
        }
        val engine = newEngine(env)
        var capturedSystemStop: (() -> Unit)? = null

        engine.startScreenMirror(testDevice(), "Pantalla del teléfono", 720) { onSystemStop ->
            capturedSystemStop = onSystemStop
            ScreenMirrorHub()
        }
        awaitUntil { engine.sessionState.value.isCasting && !engine.sessionState.value.isBuffering }

        val activeState = engine.sessionState.value
        assertTrue(activeState.isScreenMirroring)
        assertFalse(activeState.canSeek)
        assertEquals(720, activeState.quality)
        assertEquals(false, env.lastSeekable)
        assertTrue("El espejo de pantalla no debe ensuciar el historial", env.recordedHistory.isEmpty())

        // Si el usuario detiene desde Castly, corta la captura de pantalla inmediatamente
        engine.stop()
        assertFalse(engine.sessionState.value.isCasting)
        assertFalse(engine.sessionState.value.isScreenMirroring)
        assertTrue(env.screenMirrorStopped.get() >= 1)

        // Si el sistema detiene MediaProjection (pill de Android), también cierra el cast cleanly
        val stopsBefore = env.screenMirrorStopped.get()
        capturedSystemStop = null // el aviso de la transmisión anterior ya no vale: hay que esperar el nuevo
        engine.startScreenMirror(testDevice(), "Pantalla del teléfono", 540) { onSystemStop ->
            capturedSystemStop = onSystemStop
            ScreenMirrorHub()
        }
        awaitUntil { engine.sessionState.value.isCasting && capturedSystemStop != null }
        capturedSystemStop!!.invoke()
        awaitUntil { !engine.sessionState.value.isCasting }
        assertTrue(env.screenMirrorStopped.get() > stopsBefore)
        assertNull(engine.failure.value)
    }

    @Test
    fun `pasar del espejo de pantalla a la cola no deja el espejo como video anterior`() = runBlocking {
        val ep = VideoUrl("https://cdn/ep.m3u8", StreamType.HLS, title = "Ep")
        val env = FakeCastEnvironment().apply { queue += ep }
        val engine = newEngine(env)
        engine.startScreenMirror(testDevice(), "Pantalla del teléfono", 720) { ScreenMirrorHub() }
        awaitUntil { engine.sessionState.value.isCasting && !engine.sessionState.value.isBuffering }

        engine.playNext()
        awaitUntil { !engine.sessionState.value.isBuffering && engine.sessionState.value.videoTitle == "Ep" }

        assertFalse(engine.sessionState.value.isScreenMirroring)
        assertNull(engine.sessionState.value.previousVideoTitle)
        engine.playPrevious()
        assertEquals("Ep", engine.sessionState.value.videoTitle)
        assertTrue(env.queue.isEmpty())
    }

    private fun FakeCastEnvironment.sessionStateActiveOrPolled(engine: CastSessionEngine, expectedPos: Long): Boolean =
        engine.sessionState.value.isCasting && engine.sessionState.value.positionMs == expectedPos

    private val episode1 = VideoUrl(
        "https://cdn/1.m3u8", StreamType.HLS, mapOf("User-Agent" to "UA", "Referer" to "https://site/"),
        title = "Serie 1x01", pageUrl = "https://site/1x01", nextPage = "https://site/1x02"
    )

    /** Castea [video], lo deja llegar al final y espera a que pase algo después. */
    private suspend fun playToTheEnd(env: FakeCastEnvironment, video: VideoUrl, done: (CastSessionEngine) -> Boolean): CastSessionEngine {
        env.positionInfo = DlnaController.PositionInfo(110_000L, 120_000L, "http://192.168.1.10:46000/s/stream.ts")
        val engine = newEngine(
            env,
            EngineConfig(
                ioDispatcher = Dispatchers.Default, pollIntervalMs = 15L, naturalEndMs = 30_000L,
                watcherFactory = { PlaybackWatcher(stoppedAfterMs = 20L) }
            )
        )
        engine.castTo(testDevice(), video)
        awaitUntil { engine.sessionState.value.positionMs == 110_000L }
        env.transportInfo = DlnaController.TransportInfo("STOPPED", "OK")
        awaitUntil {
            env.now.addAndGet(30L)
            done(engine)
        }
        return engine
    }

    @Test
    fun `al terminar un capitulo abre la pagina del siguiente y lo manda`() = runBlocking {
        val asked = CopyOnWriteArrayList<VideoUrl>()
        val env = FakeCastEnvironment().apply {
            onFreshVideo = {
                asked += it
                VideoUrl("https://cdn/2.m3u8", StreamType.HLS, title = "Serie 1x02", pageUrl = it.url, nextPage = "https://site/1x03")
            }
        }
        val engine = playToTheEnd(env, episode1) { env.castCalls.size >= 2 }

        val page = asked.single()
        assertTrue(page.isPendingPage)
        assertEquals("https://site/1x02", page.url)
        assertEquals("solo viaja el User-Agent", mapOf("User-Agent" to "UA"), page.headers)
        assertEquals("Serie 1x02", engine.sessionState.value.videoTitle)
        assertTrue("queda listo para seguir con el 1x03", engine.sessionState.value.hasNextEpisode)
    }

    @Test
    fun `la cola va antes que el siguiente capitulo`() = runBlocking {
        val env = FakeCastEnvironment().apply { queue += VideoUrl("https://cdn/peli.m3u8", StreamType.HLS, title = "Peli") }
        val engine = playToTheEnd(env, episode1) { env.castCalls.size >= 2 }
        assertEquals("Peli", engine.sessionState.value.videoTitle)
    }

    @Test
    fun `con el ajuste apagado termina ahi pero el boton Siguiente anda igual`() = runBlocking {
        val env = FakeCastEnvironment().apply { autoNext = false }
        playToTheEnd(env, episode1) { !it.sessionState.value.isCasting }
        assertEquals(1, env.castCalls.size)

        val manual = FakeCastEnvironment().apply {
            autoNext = false
            onFreshVideo = { VideoUrl("https://cdn/2.m3u8", StreamType.HLS, title = "Serie 1x02", pageUrl = it.url) }
        }
        val engine = newEngine(manual)
        engine.castTo(testDevice(), episode1)
        assertTrue(engine.sessionState.value.hasNextEpisode)
        engine.playNext()
        awaitUntil { manual.castCalls.size >= 2 }
        assertEquals("Serie 1x02", engine.sessionState.value.videoTitle)
        assertFalse(engine.sessionState.value.hasNextEpisode)
    }

    @Test
    fun `si el siguiente capitulo no se puede abrir corta sin quedar colgado`() = runBlocking {
        val env = FakeCastEnvironment().apply { onFreshVideo = { null } }
        val engine = playToTheEnd(env, episode1) { !it.sessionState.value.isCasting }
        assertEquals(1, env.castCalls.size)
        assertTrue(env.playbackServiceStopped.get() > 0)
        assertFalse(engine.sessionState.value.isBuffering)
    }

    @Test
    fun `el link al siguiente puede aparecer despues de mandar el video`() = runBlocking {
        val env = FakeCastEnvironment()
        val engine = newEngine(env)
        engine.castTo(testDevice(), episode1.copy(nextPage = null))
        assertFalse(engine.sessionState.value.hasNextEpisode)
        engine.onNextEpisodeFound("https://site/otra", "https://site/otra-2")
        assertFalse("es de otra página", engine.sessionState.value.hasNextEpisode)
        engine.onNextEpisodeFound("https://site/1x01", "https://site/1x02")
        assertTrue(engine.sessionState.value.hasNextEpisode)
    }

    private val saved = VideoUrl("https://cdn/viejo.m3u8", StreamType.HLS, title = "Canal", pageUrl = "https://canales/?o=3")

    /** Solo abre el stream nuevo: el guardado contesta 403, como un enlace vencido. */
    private fun expiredEnv() = FakeCastEnvironment().apply {
        val ok = onPrepare
        onPrepare = { video, choice, cap, report ->
            if ("viejo" in video.url) throw java.io.IOException("HTTP 403") else ok(video, choice, cap, report)
        }
    }

    @Test
    fun `si el enlace del historial vencio abre la pagina y manda el nuevo`() = runBlocking {
        val env = expiredEnv().apply { onReopen = { it.copy(url = "https://cdn/nuevo.m3u8") } }
        val engine = newEngine(env)
        engine.startRecast(testDevice(), saved)
        awaitUntil { env.recordedHistory.isNotEmpty() }
        assertEquals("https://cdn/nuevo.m3u8", env.recordedHistory.single().first.url)
        assertEquals(1, env.reopened.size)
        assertNull(engine.failure.value)
    }

    @Test
    fun `si la pagina tampoco da el video avisa y no insiste`() = runBlocking {
        val none = expiredEnv()
        val engine = newEngine(none)
        engine.startRecast(testDevice(), saved)
        awaitUntil { engine.sessionState.value.error != null }
        assertEquals(1, none.reopened.size)

        // Y si lo que encuentra tampoco abre, no queda dando vueltas
        val again = expiredEnv().apply { onReopen = { it } }
        val other = newEngine(again)
        other.startRecast(testDevice(), saved)
        awaitUntil { other.sessionState.value.error != null }
        assertEquals(1, again.reopened.size)
    }

    @Test
    fun `detener mientras reabre la pagina no manda nada`() = runBlocking {
        val env = expiredEnv().apply { onReopen = { delay(300); it.copy(url = "https://cdn/nuevo.m3u8") } }
        val engine = newEngine(env)
        engine.startRecast(testDevice(), saved)
        awaitUntil { env.reopened.isNotEmpty() }
        engine.stop()
        delay(500)
        assertTrue(env.castCalls.isEmpty())
        assertFalse(engine.sessionState.value.isCasting)
    }

    @Test
    fun `cambiar solo los subtitulos no vuelve a pedir el video y avisa si no cargan`() = runBlocking {
        val env = FakeCastEnvironment()
        val engine = newEngine(env)
        engine.castTo(testDevice(), VideoUrl("https://cdn/v.m3u8", StreamType.HLS, title = "Peli"))
        assertEquals(1, env.prepareChoices.size)
        engine.changeChoice(engine.choice.value.copy(subtitles = true, subtitleUrl = "https://cdn/en.vtt"))
        awaitUntil { env.castCalls.size == 2 }
        assertEquals("mismo video", 1, env.prepareChoices.size)
        assertTrue(env.messages.any { "subtítulos elegidos" in it })

        // Calidad y enseguida subtítulos: el segundo cambio no puede perder el primero
        engine.changeChoice(engine.choice.value.copy(maxHeight = 480))
        engine.changeChoice(engine.choice.value.copy(subtitleOffsetMs = 500L))
        awaitUntil { env.castCalls.size == 3 }
        assertEquals(480, env.prepareChoices.last().first.maxHeight)
    }

    @Test
    fun `al cambiar de video guarda por donde iba el anterior`() = runBlocking {
        val env = FakeCastEnvironment().apply { positionInfo = DlnaController.PositionInfo(50_000L, 120_000L, "x") }
        val engine = newEngine(env, EngineConfig(ioDispatcher = Dispatchers.Default, pollIntervalMs = 15L, progressSaveEvery = 10_000))
        engine.castTo(testDevice(), VideoUrl("https://cdn/a.m3u8", StreamType.HLS, title = "A"))
        awaitUntil { engine.sessionState.value.positionMs == 50_000L }
        engine.startRecast(testDevice(), VideoUrl("https://cdn/b.m3u8", StreamType.HLS, title = "B"))
        awaitUntil { env.castCalls.size == 2 }
        assertTrue(env.progressUpdates.any { it.first == 50_000L })

        // Lo mismo al mandar otro video desde el navegador, que es otro camino
        awaitUntil { engine.sessionState.value.positionMs == 50_000L }
        env.progressUpdates.clear()
        engine.startCast(testDevice(), VideoUrl("https://cdn/c.m3u8", StreamType.HLS, title = "C"))
        awaitUntil { env.castCalls.size == 3 }
        assertTrue(env.progressUpdates.any { it.first == 50_000L })
    }
}
