package com.personal.castly.cast

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** El cast completo (estado, Stop si hace falta, SetAVTransportURI y Play) contra un TV falso con distintas mañas. */
class DlnaCastTest {

    private val url = "http://192.168.0.10:46000/stream.ts?id=ab12cd34&t=1"

    private fun cast(tv: FakeRenderer, mimeTypes: List<String> = DlnaController.TS_MIME_TYPES, offered: MutableList<String> = mutableListOf()) =
        runBlocking { DlnaController.cast(tv.device, url, "Partido", mimeTypes, seekable = false) { offered += it } }

    @Test
    fun happyPath() = FakeRenderer().use { tv ->
        assertEquals(DlnaController.CastResult.Ok, cast(tv))
        assertEquals("sin nada andando no hace falta Stop", listOf("GetTransportInfo", "SetAVTransportURI", "GetTransportInfo", "Play"), tv.actions())
        // Entre comillas: hay TVs que rechazan el SOAPAction sin ellas
        assertEquals("\"urn:schemas-upnp-org:service:AVTransport:1#Play\"", tv.calls.first { it.action == "Play" }.soapAction)
        val setUri = tv.calls.first { it.action == "SetAVTransportURI" }.body
        assertTrue("la URI va escapada", setUri.contains("<CurrentURI>http://192.168.0.10:46000/stream.ts?id=ab12cd34&amp;t=1</CurrentURI>"))
    }

    @Test
    fun everyStepGoesToTheCastReport() = FakeRenderer().use { tv ->
        tv.rejectedMimeTypes = setOf("video/mpeg")
        val steps = mutableListOf<String>()
        runBlocking { DlnaController.cast(tv.device, url, "Partido", DlnaController.TS_MIME_TYPES, seekable = false, trace = { steps += it }) }
        assertEquals(
            listOf(
                "Estado antes de mandar: NO_MEDIA_PRESENT / OK",
                "SetAVTransportURI como video/mpeg: error 714 (Error 714)",
                "SetAVTransportURI como video/mp2t: OK",
                "Estado antes de Play: STOPPED / OK",
                "Play: OK"
            ),
            steps
        )
    }

    @Test
    fun aPlayingTvIsStoppedAndGivenTimeBeforeTheNewVideo() = FakeRenderer().use { tv ->
        // El Philips 43PFG5102 que recibe la URI apenas 0,3 s después del Stop queda colgado
        tv.state = "PLAYING"
        assertEquals(DlnaController.CastResult.Ok, cast(tv))
        assertEquals(listOf("GetTransportInfo", "Stop", "GetTransportInfo", "SetAVTransportURI", "GetTransportInfo", "Play"), tv.actions())
        val stop = tv.calls.first { it.action == "Stop" }.atMs
        val setUri = tv.calls.first { it.action == "SetAVTransportURI" }.atMs
        assertTrue("SetAVTransportURI ${setUri - stop} ms después del Stop", setUri - stop >= DlnaController.stopSettleMs)
    }

    @Test
    fun rejectedMimeTypeFallsBackToTheNextOne() = FakeRenderer().use { tv ->
        tv.rejectedMimeTypes = setOf("video/mpeg")
        val offered = mutableListOf<String>()
        assertEquals(DlnaController.CastResult.Ok, cast(tv, offered = offered))
        assertEquals("el servidor tiene que saber con qué tipo contestar", listOf("video/mpeg", "video/mp2t"), offered)
        assertEquals(2, tv.actions().count { it == "SetAVTransportURI" })
    }

    @Test
    fun everyMimeTypeRejectedGivesAClearMessage() = FakeRenderer().use { tv ->
        tv.rejectedMimeTypes = DlnaController.TS_MIME_TYPES.toSet()
        val result = cast(tv)
        assertEquals(DlnaController.CastResult.Failed("El TV no acepta este formato de video."), result)
        assertTrue("no manda Play si no aceptó el video", "Play" !in tv.actions())
    }

    @Test
    fun busyPlayIsRetried() = FakeRenderer().use { tv ->
        tv.busyPlays.set(2)
        assertEquals(DlnaController.CastResult.Ok, cast(tv))
        assertEquals(3, tv.actions().count { it == "Play" })
    }

    @Test
    fun waitsWhileTheTvIsLoading() = FakeRenderer().use { tv ->
        tv.loadingPolls.set(3)
        assertEquals(DlnaController.CastResult.Ok, cast(tv))
        val actions = tv.actions()
        assertEquals("Play recién cuando dejó de cargar", 1 + 3, actions.count { it == "GetTransportInfo" })
        assertEquals("Play", actions.last())
    }

    @Test
    fun wrongControlUrlIsReported() = FakeRenderer().use { tv ->
        // Lo que pasaba al elegir la entrada "control remoto" de una Samsung en vez del MediaRenderer
        val notARenderer = tv.device.copy(avTransportControlUrl = "${tv.baseUrl}/control/AVTransport")
        val result = runBlocking { DlnaController.cast(notARenderer, url, "x", listOf("video/mpeg"), seekable = false) }
        assertEquals(DlnaController.CastResult.Failed("El TV no reconoció el pedido. Buscá el TV de nuevo y volvé a elegirlo."), result)
    }

    @Test
    fun noAnswerSuggestsAcceptingTheTvPrompt() {
        val gone = FakeRenderer().use { it.device } // servidor cerrado: conexión rechazada
        val result = runBlocking { DlnaController.cast(gone, url, "x", listOf("video/mpeg"), seekable = false) }
        assertTrue(result.toString(), (result as DlnaController.CastResult.Failed).message.contains("aviso pidiendo permiso"))
    }

    @Test
    fun mimeTypesFollowTheSinkAndThenWhatWorked() = FakeRenderer().use { tv ->
        tv.sink = "http-get:*:video/mp4:*,http-get:*:video/mp2t:*,http-get:*:audio/mpeg:*"
        val ordered = runBlocking { DlnaController.mimeTypesFor(tv.device, DlnaController.TS_MIME_TYPES) }
        assertEquals(listOf("video/mp2t", "video/mpeg", "video/vnd.dlna.mpeg-tts"), ordered)

        // Si después un TV acepta otro tipo, ese pasa a ser el primero para ese TV
        tv.rejectedMimeTypes = setOf("video/mp2t")
        assertEquals(DlnaController.CastResult.Ok, cast(tv, ordered))
        val again = runBlocking { DlnaController.mimeTypesFor(tv.device, DlnaController.TS_MIME_TYPES) }
        assertEquals("video/mpeg", again.first())
    }

    @Test
    fun orderMimeTypesWithoutSink() {
        val candidates = DlnaController.TS_MIME_TYPES
        assertEquals(candidates, DlnaController.orderMimeTypes(candidates, null, null))
        assertEquals(listOf("video/vnd.dlna.mpeg-tts", "video/mpeg", "video/mp2t"),
            DlnaController.orderMimeTypes(candidates, null, "video/vnd.dlna.mpeg-tts"))
        assertEquals("un preferido que no es candidato se ignora", candidates,
            DlnaController.orderMimeTypes(candidates, null, "video/mp4"))
    }

    @Test
    fun soapValuesIgnorePrefixesAndAreUnescaped() {
        val response = DlnaController.SoapResponse(200,
            "<s:Body><u:GetPositionInfoResponse><Track>1</Track><TrackURI>http://x/stream.ts?id=1&amp;t=2</TrackURI>" +
                "<m:RelTime xmlns:m=\"y\">0:01:05</m:RelTime></u:GetPositionInfoResponse></s:Body>")
        assertEquals("http://x/stream.ts?id=1&t=2", response.value("TrackURI"))
        assertEquals("0:01:05", response.value("RelTime"))
        assertEquals(null, response.value("TrackDuration"))
    }

    @Test
    fun parseSink() {
        assertEquals(setOf("video/mp4", "video/mpeg", "application/vnd.apple.mpegurl"), DlnaController.parseSink(
            "http-get:*:video/mp4:DLNA.ORG_PN=AVC_MP4_HP_HD_AAC, http-get:*:video/mpeg:*,http-get:*:application/vnd.apple.mpegurl:*,basura"
        ))
    }

    @Test
    fun autoPlayTvAfterSetUriSucceedsWithoutPlayCommand() = FakeRenderer().use { tv ->
        tv.autoPlayOnSetUri = true
        tv.busyPlays.set(10)
        assertEquals(DlnaController.CastResult.Ok, cast(tv))
        assertTrue("no manda Play si el TV ya arrancó solo", "Play" !in tv.actions())
    }

    @Test
    fun upnpErrorParsesNamespacedAndAttributedErrorCode() {
        val resp = DlnaController.SoapResponse(
            500,
            """<s:Fault><detail><u:UPnPError xmlns:u="urn:schemas-upnp-org:control-1-0"><u:errorCode xmlns:x="y"> 714 </u:errorCode></u:UPnPError></detail></s:Fault>"""
        )
        assertEquals(714, resp.upnpError)
    }

    @Test
    fun unescapeXmlHandlesInvalidCodePointsSafely() {
        assertEquals("A &#99999999; &#x110000;", DlnaController.unescapeXml("&#X41; &#99999999; &#x110000;"))
    }

    @Test
    fun escapeXmlStripsIllegalControlCharactersButPreservesWhitespace() {
        assertEquals("Hola\tMundo\r\nOK", DlnaController.escapeXml("Hola\u0000\tMundo\u0007\r\n\u001FOK\uFFFF"))
    }

    @Test
    fun parseUpnpTimeOrNullDistinguishesMissingFromZero() {
        assertEquals(null, DlnaController.parseUpnpTimeOrNull("NOT_IMPLEMENTED"))
        assertEquals(null, DlnaController.parseUpnpTimeOrNull(""))
        assertEquals(null, DlnaController.parseUpnpTimeOrNull(null))
        assertEquals(0L, DlnaController.parseUpnpTimeOrNull("0:00:00"))
        assertEquals(65_000L, DlnaController.parseUpnpTimeOrNull("0:01:05"))
    }
}
