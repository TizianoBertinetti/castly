package com.personal.castly.cast

import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.MediaStreamServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Qué causa le muestra el informe al usuario según lo que pasó con el TV, el celular y la página. */
class CastReportTest {

    private var now = 1_000_000L

    private val tv = DiscoveredDevice(
        id = "uuid:philips-43",
        friendlyName = "[TV] Philips 43",
        manufacturer = "Philips",
        modelName = "43PFG5102/77",
        address = "192.168.1.33",
        locationUrl = "http://192.168.1.33:49152/dmr.xml",
        avTransportControlUrl = "http://192.168.1.33:49152/avt",
        renderingControlUrl = "",
        server = "Linux/3.10 UPnP/1.0 Philips-DMR/1.0"
    )

    private val video = VideoUrl(
        url = "https://cdn.example/hls/master.m3u8",
        type = StreamType.HLS,
        sourceFrame = "https://player.example/e/abc",
        title = "La película",
        pageUrl = "https://videos.example/pelicula/la-pelicula"
    )

    private fun report(tvAddress: String = "192.168.1.33") = CastReport(tv.copy(address = tvAddress), video) { now }

    /** Un cast que el TV aceptó: el video quedó listo y el TV recibió Play. */
    private fun castedReport(kind: MediaStreamServer.Kind = MediaStreamServer.Kind.HLS_TS, tvAddress: String = "192.168.1.33") =
        report(tvAddress).apply {
            streamReady(MediaStreamServer.Session("ab12cd34", kind, video.url, emptyMap()), "http://192.168.1.20:46000/stream.ts?id=ab12cd34&t=1")
            step("Play: OK")
        }

    private fun CastReport.tvConnection(bytes: Long, sendingMs: Long = 100, waitingMs: Long = 100, end: String = "el TV cortó (Connection reset)") {
        val connection = stats.connect("GET", null, "Philips TV DLNA")
        connection.waited(waitingMs * 1_000_000)
        if (bytes > 0) connection.sent(bytes.toInt(), sendingMs * 1_000_000)
        now += 2_000
        connection.finish(end)
    }

    @Test
    fun pageThatRejectsTheVideoBeforeCasting() {
        val report = report()
        report.prepareFailed("HTTP 403 en https://cdn.example/hls/master.m3u8")
        report.finish("No se pudo abrir el video: HTTP 403 en https://cdn.example/hls/master.m3u8")
        assertTrue(report.failed)
        assertEquals("La página no dejó bajar el video", report.diagnose().title)
    }

    @Test
    fun tvThatNeverAsksForTheVideo() {
        val report = castedReport()
        report.tvState("STOPPED", "OK", null)
        report.finish(PlaybackWatcher.COULD_NOT_PLAY)
        val diagnosis = report.diagnose()
        assertEquals("El TV no le pidió el video al celular", diagnosis.title)
        assertTrue(diagnosis.advice, "mismo Wi-Fi" in diagnosis.advice)
    }

    @Test
    fun lockedTvIsToldToBeRestarted() {
        val locked = DlnaController.describeFailure(DlnaController.SoapResponse(500, "<errorCode>705</errorCode><errorDescription>Transport locked</errorDescription>"))
        val report = report().apply { castFailed(locked); finish(locked) }
        assertEquals("El TV quedó trabado", report.diagnose().title)
        assertTrue(report.diagnose().advice, "Apagalo y prendelo" in report.diagnose().advice)
        assertFalse("otro servidor no lo destraba", "otro servidor" in report.diagnose().advice)
    }

    @Test
    fun tvStuckLoadingIsToldToBeUnplugged() {
        val report = castedReport()
        report.tvState("TRANSITIONING", "OK", null)
        report.finish(PlaybackWatcher.NEVER_REQUESTED)
        assertTrue(report.failed)
        val diagnosis = report.diagnose()
        assertEquals("El TV no le pidió el video al celular", diagnosis.title)
        assertTrue(diagnosis.advice, "desenchufalo" in diagnosis.advice)
    }

    @Test
    fun phoneAndTvOnDifferentNetworksIsNamed() {
        val report = castedReport(tvAddress = "192.168.0.50")
        report.finish(PlaybackWatcher.COULD_NOT_PLAY)
        val advice = report.diagnose().advice
        assertTrue(advice, "192.168.1.20" in advice && "192.168.0.50" in advice && "redes distintas" in advice)
    }

    @Test
    fun pageThatRejectsTheSegmentsWhileTheTvWaits() {
        val report = castedReport()
        report.stats.sourceError("Segmento 0 (intento 1 de 3): HTTP 403 en https://cdn.example/hls/0.ts")
        report.tvConnection(bytes = 0, waitingMs = 6_000)
        report.finish(PlaybackWatcher.COULD_NOT_PLAY)
        val diagnosis = report.diagnose()
        assertEquals("La página no entregó el video", diagnosis.title)
        assertTrue(diagnosis.advice, "HTTP 403" in diagnosis.advice)
    }

    @Test
    fun tvThatHangsUpWithTheVideoReadyIsNotThePagesFault() {
        val report = castedReport()
        report.stats.segmentLoaded(8_000_000, 300)
        report.tvConnection(bytes = 0)
        report.finish(PlaybackWatcher.COULD_NOT_PLAY)
        assertEquals("El TV no pudo abrir el video", report.diagnose().title)
    }

    @Test
    fun pageThatNeverDeliversAnything() {
        val report = castedReport()
        report.tvConnection(bytes = 0, waitingMs = 2_000)
        report.finish(PlaybackWatcher.COULD_NOT_PLAY)
        assertEquals("La página no entregó el video", report.diagnose().title)
    }

    @Test
    fun tvThatGetsTheVideoButCannotOpenIt() {
        val report = castedReport()
        repeat(4) { report.tvConnection(bytes = 2_500_000) } // el TV reintenta y abandona
        report.tvState("STOPPED", "ERROR_OCCURRED", null)
        report.finish(PlaybackWatcher.COULD_NOT_PLAY)
        val diagnosis = report.diagnose()
        assertEquals("El TV no pudo abrir el video", diagnosis.title)
        assertTrue(diagnosis.advice, "9.5 MB" in diagnosis.advice)
        assertFalse("en TS no hay que culpar al MP4 fragmentado", "MP4 fragmentado" in diagnosis.advice)
    }

    @Test
    fun fragmentedMp4IsMentionedAsTheLikelyFormatProblem() {
        val report = castedReport(MediaStreamServer.Kind.HLS_FMP4)
        report.tvConnection(bytes = 3_000_000)
        report.finish(PlaybackWatcher.COULD_NOT_PLAY)
        assertTrue("MP4 fragmentado" in report.diagnose().advice)
    }

    @Test
    fun slowPageIsBlamedInsteadOfTheTv() {
        val report = castedReport()
        report.tvConnection(bytes = 400_000, waitingMs = 8_000, sendingMs = 300)
        report.finish(PlaybackWatcher.COULD_NOT_PLAY)
        assertEquals("La página mandaba el video muy lento", report.diagnose().title)
    }

    @Test
    fun slowWifiToTheTv() {
        val report = castedReport()
        report.tvConnection(bytes = 900_000, waitingMs = 200, sendingMs = 9_000)
        report.finish(PlaybackWatcher.COULD_NOT_PLAY)
        val diagnosis = report.diagnose()
        assertEquals("El video no le llegaba bien al TV", diagnosis.title)
        assertTrue(diagnosis.advice, "cable" in diagnosis.advice)
    }

    @Test
    fun pageThatStopsInTheMiddleOfTheMovie() {
        val report = castedReport()
        now += 5_000
        report.tvState("PLAYING", "OK", 1_000)
        now += 600_000
        report.stats.sourceError("Segmento 300 perdido tras 3 intentos", lostVideo = true)
        report.finish(PlaybackWatcher.TV_ERROR)
        val diagnosis = report.diagnose()
        assertEquals("La página dejó de mandar el video", diagnosis.title)
        assertTrue(diagnosis.advice, "Segmento 300" in diagnosis.advice)
    }

    /** Cuando la página corta, el TV recibe un fin de stream normal y dice STOPPED/OK como al final de la película. */
    @Test
    fun pageThatEndsTheStreamLooksLikeTheEndButIsNot() {
        val report = castedReport()
        report.tvState("PLAYING", "OK", 1_000)
        now += 3_600_000
        report.stats.sourceEnded("La página dejó de entregar el video: 5 segmentos seguidos perdidos (desde el 1800)")
        report.finish(PlaybackWatcher.STOPPED_ON_TV)
        assertTrue("tiene que avisar y ofrecer el informe", report.failed)
        val diagnosis = report.diagnose()
        assertEquals("La página dejó de mandar el video", diagnosis.title)
        assertTrue(diagnosis.advice, "5 segmentos seguidos" in diagnosis.advice)
    }

    @Test
    fun aLostSegmentFollowedByTheRealEndIsNotAProblem() {
        val report = castedReport()
        report.tvState("PLAYING", "OK", 1_000)
        now += 600_000
        report.stats.segmentDropped(300, 3)
        now += 3_000_000
        report.finish(PlaybackWatcher.STOPPED_ON_TV)
        assertFalse(report.failed)
    }

    /**
     * El informe del papá (moto g56 + Samsung): con la pantalla apagada el celular rearmó su red y
     * cortó la conexión. Decía "El TV cortó por un error".
     */
    @Test
    fun phoneThatDropsItsWifiIsNotTheTvsFault() {
        val report = castedReport()
        now += 1_200
        report.tvState("PLAYING", "OK", 0)
        val connection = report.stats.connect("GET", null, "Samsung")
        connection.sent(10_800_000, 76_900_000_000)
        now += 83_400
        connection.finish("${MediaStreamServer.PHONE_NETWORK_DROP} (Software caused connection abort)")
        report.tvState(null, null, null)
        report.tvState("STOPPED", "ERROR_OCCURRED", 89_000)
        report.finish(PlaybackWatcher.TV_ERROR)
        assertTrue(report.failed)
        assertEquals("El Wi-Fi del celular se cortó", report.diagnose().title)
    }

    @Test
    fun phoneDropThatLooksLikeTheEndStillAsksForAttention() {
        val report = castedReport()
        report.tvState("PLAYING", "OK", 1_000)
        now += 60_000
        report.stats.connect("GET", null, "TV").finish("${MediaStreamServer.PHONE_NETWORK_DROP} (Software caused connection abort)")
        report.finish(PlaybackWatcher.STOPPED_ON_TV)
        assertTrue(report.failed)
    }

        @Test
    fun retriesThatWorkedAreNotBlamed() {
        val report = castedReport()
        report.tvState("PLAYING", "OK", 1_000)
        now += 60_000
        report.stats.sourceError("Segmento 10 (intento 1 de 3): timeout")
        report.finish(PlaybackWatcher.TV_ERROR)
        assertEquals("El TV cortó por un error", report.diagnose().title)
    }

    @Test
    fun onlyRealProblemsAskForAttention() {
        fun endedWith(result: String) = castedReport().apply { finish(result) }.failed
        assertFalse(endedWith(CastReport.STOPPED_BY_USER))
        assertFalse(endedWith(CastReport.REPLACED))
        assertFalse("el fin del video no es un error", endedWith(PlaybackWatcher.STOPPED_ON_TV))
        assertFalse(endedWith(PlaybackWatcher.OTHER_CONTENT))
        assertTrue(endedWith(PlaybackWatcher.COULD_NOT_PLAY))
        assertTrue(endedWith(PlaybackWatcher.LOST))
        assertFalse("en curso", castedReport().failed)
    }

    @Test
    fun reportHasWhatIsNeededToDiagnoseFromAnotherHouse() {
        val report = castedReport()
        report.protocolInfo = "http-get:*:video/mpeg:DLNA.ORG_PN=MPEG_TS_HD_NA;DLNA.ORG_OP=01," +
            "http-get:*:video/mp4:DLNA.ORG_PN=AVC_MP4_HP_HD_AAC,http-get:*:video/mpeg:DLNA.ORG_PN=AVC_TS_HD_50_AC3"
        report.tvState("TRANSITIONING", "OK", null)
        report.tvState("TRANSITIONING", "OK", null)
        report.tvConnection(bytes = 2_000_000)
        report.tvState("STOPPED", "ERROR_OCCURRED", null)
        report.finish(PlaybackWatcher.COULD_NOT_PLAY)

        val text = report.toText(listOf("Celular: motorola moto g56 · Android 15 (API 35)"))
        listOf(
            "Resultado: ${PlaybackWatcher.COULD_NOT_PLAY}",
            "Diagnóstico: El TV no pudo abrir el video",
            "Philips 43PFG5102/77 · 192.168.1.33",
            "Software del TV: Linux/3.10 UPnP/1.0 Philips-DMR/1.0",
            "Formatos que dice aceptar: video/mpeg, video/mp4",
            "Perfiles DLNA: MPEG_TS_HD_NA, AVC_MP4_HP_HD_AAC, AVC_TS_HD_50_AC3",
            "El TV se presenta como: Philips TV DLNA",
            "Celular: motorola moto g56",
            "Página: https://videos.example/pelicula/la-pelicula",
            "Reproductor: https://player.example/e/abc",
            "Se manda como: HLS convertido a MPEG-TS continuo",
            "Para el TV: http://192.168.1.20:46000/stream.ts",
            "TV: STOPPED / ERROR_OCCURRED",
            "Pedidos del TV al celular: 1",
            "#1 +0.0 s GET: 1.9 MB en 2.0 s",
            "el TV cortó (Connection reset)"
        ).forEach { assertTrue("falta \"$it\" en:\n$text", it in text) }
        assertEquals("los estados repetidos se anotan una vez", 1, Regex("TV: TRANSITIONING").findAll(text).count())
    }

    @Test
    fun sinkSummary() {
        val (mimes, profiles) = CastReport.summarizeSink(
            "http-get:*:video/mpeg:DLNA.ORG_PN=AVC_TS_HD_EU_ISO;DLNA.ORG_FLAGS=8d,http-get:*:video/mpeg:*,http-get:*:audio/mpeg:*"
        )
        assertEquals(listOf("video/mpeg", "audio/mpeg"), mimes)
        assertEquals(listOf("AVC_TS_HD_EU_ISO"), profiles)
    }

    @Test
    fun recoveredPhoneDropOnEarlierStreamDoesNotMaskLaterTvError() {
        val report = castedReport()
        now += 1_200
        report.tvState("PLAYING", "OK", 0)
        // Primera conexión sufrió corte de red del celular, luego se retomó con un stream nuevo
        val firstConnection = report.stats.connect("GET", null, "Samsung")
        now += 1_000
        firstConnection.sent(200_000, 100_000_000)
        firstConnection.finish(MediaStreamServer.PHONE_NETWORK_DROP)

        // En el stream retomado, el que corta con error es el TV
        now += 500
        report.streamReady(
            MediaStreamServer.Session("ef56ab78", MediaStreamServer.Kind.HLS_TS, video.url, emptyMap()),
            "http://192.168.1.20:46000/stream.ts?id=ef56ab78&t=1"
        )
        report.step("Play: OK")
        now += 500
        report.tvConnection(bytes = 400_000, waitingMs = 100, sendingMs = 100, end = "el TV cortó (Connection reset)")
        report.finish(PlaybackWatcher.TV_ERROR)

        val diagnosis = report.diagnose()
        assertFalse("No debe culpar un corte previo ya recuperado: ${diagnosis.title}", "celular" in diagnosis.title.lowercase())
        assertFalse("No debe atribuirlo a batería/red de pantalla apagada: ${diagnosis.advice}", "pantalla apagada" in diagnosis.advice.lowercase())
    }

    @Test
    fun phoneDropIsSeenAfterTheStoredConnections() {
        val report = castedReport()
        report.tvState("PLAYING", "OK", 1_000)
        repeat(30) { report.stats.connect("GET", null, "TV").finish("terminó") }
        now += 60_000
        report.stats.connect("GET", null, "TV").finish("${MediaStreamServer.PHONE_NETWORK_DROP} (Software caused connection abort)")
        report.finish(PlaybackWatcher.STOPPED_ON_TV)
        assertTrue(report.failed)
    }
}
