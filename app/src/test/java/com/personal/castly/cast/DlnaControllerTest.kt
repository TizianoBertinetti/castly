package com.personal.castly.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests verifying DLNA SOAP payload formatting, DIDL-Lite generation,
 * entity escaping, and RFC URL resolution for Philips Smart TVs.
 */
class DlnaControllerTest {

    @Test
    fun testEscapeXml_nullReturnsEmpty() {
        assertEquals("", DlnaController.escapeXml(null))
    }

    @Test
    fun testEscapeXml_plainStringUnchanged() {
        val input = "SimpleVideoTitle123"
        assertEquals(input, DlnaController.escapeXml(input))
    }

    @Test
    fun testEscapeXml_allSpecialCharacters() {
        val raw = "Tom & Jerry: <The Movie> 'Special' \"Edition\""
        val expected = "Tom &amp; Jerry: &lt;The Movie&gt; &apos;Special&apos; &quot;Edition&quot;"
        assertEquals(expected, DlnaController.escapeXml(raw))
    }

    @Test
    fun testBuildDidlLite_mp4ProfileAndDlnaFlags() {
        val title = "Big Buck Bunny"
        val videoUrl = "http://192.168.0.64:8080/video.mp4"
        val didl = DlnaController.buildDidlLite(title, videoUrl, "video/mp4")

        // Root element and namespaces
        assertTrue("Must contain DIDL-Lite root", didl.contains("<DIDL-Lite"))
        assertTrue("Must contain DIDL-Lite namespace", didl.contains("xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\""))
        assertTrue("Must contain dc namespace", didl.contains("xmlns:dc=\"http://purl.org/dc/elements/1.1/\""))
        assertTrue("Must contain upnp namespace", didl.contains("xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\""))

        // Item structure
        assertTrue("Item attributes must match DLNA spec", didl.contains("<item id=\"0\" parentID=\"-1\" restricted=\"1\">"))
        assertTrue("Title element must match escaped title", didl.contains("<dc:title>$title</dc:title>"))
        assertTrue("Class element must be videoItem", didl.contains("<upnp:class>object.item.videoItem</upnp:class>"))

        // Byte-seek (OP=01) sin DLNA.ORG_PN: un perfil que el video no cumple hace que los TVs estrictos lo rechacen
        val expectedProtocolInfo = "http-get:*:video/mp4:DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
        assertTrue("protocolInfo must contain exact features string", didl.contains("protocolInfo=\"$expectedProtocolInfo\""))
        assertTrue("res element must enclose media URL", didl.contains("<res protocolInfo=\"$expectedProtocolInfo\">$videoUrl</res>"))
        assertFalse("no DLNA profile", didl.contains("DLNA.ORG_PN"))
    }

    @Test
    fun testBuildDidlLite_continuousTsStream() {
        // Lo que manda Web Video Cast para HLS convertido a TS: tipo sin features (no hay byte-seek)
        val videoUrl = "http://192.168.0.64:46000/stream.ts?id=ab12cd34&t=1"
        val didl = DlnaController.buildDidlLite("Partido", videoUrl, "video/mpeg", seekable = false)
        assertTrue(didl.contains("<res protocolInfo=\"http-get:*:video/mpeg:*\">http://192.168.0.64:46000/stream.ts?id=ab12cd34&amp;t=1</res>"))
    }

    @Test
    fun testBuildDidlLite_escapesEntitiesInTitleAndUrl() {
        val title = "Tom & Jerry: \"Special Edition\""
        val videoUrl = "http://192.168.0.64:8080/play?id=1&codec=h264"
        val didl = DlnaController.buildDidlLite(title, videoUrl)

        assertTrue("Title in DIDL must have escaped & and quotes", didl.contains("<dc:title>Tom &amp; Jerry: &quot;Special Edition&quot;</dc:title>"))
        assertTrue("URL in DIDL must have escaped &", didl.contains("http://192.168.0.64:8080/play?id=1&amp;codec=h264"))
    }

    @Test
    fun testBuildSoapEnvelope_upnpCompliantEnvelope() {
        val body = "<u:Play xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\"><InstanceID>0</InstanceID><Speed>1</Speed></u:Play>"
        val envelope = DlnaController.buildSoapEnvelope(body)

        assertTrue("Must start with XML declaration", envelope.startsWith("<?xml version=\"1.0\" encoding=\"utf-8\"?>"))
        assertTrue("Must declare SOAP envelope namespace", envelope.contains("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\""))
        // UPnP Device Architecture 1.0 §3.2.1: el Envelope DEBE llevar s:encodingStyle
        assertTrue("Must declare s:encodingStyle (UDA 1.0 §3.2.1)", envelope.contains("s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\""))
        assertTrue("Must contain <s:Body>", envelope.contains("<s:Body>"))
        assertTrue("Must contain </s:Body>", envelope.contains("</s:Body>"))
        assertTrue("Must enclose action body inside s:Body", envelope.contains(body))
    }

    @Test
    fun testHeaderSpecifications() {
        // Constants verification against docs/philips-dlna-payload.md § 3
        assertEquals("urn:schemas-upnp-org:service:AVTransport:1", DlnaController.AV_TRANSPORT_NS)
        assertEquals("DLNADOC/1.50 UPnP/1.0 Castly/1.5", DlnaController.USER_AGENT)
        assertEquals("text/xml; charset=utf-8", DlnaController.CONTENT_TYPE)

        // SOAPAction must be double-quoted
        val action = "Play"
        val expectedSoapAction = "\"${DlnaController.AV_TRANSPORT_NS}#$action\""
        assertEquals("\"urn:schemas-upnp-org:service:AVTransport:1#Play\"", expectedSoapAction)
    }

    @Test
    fun testResolveControlUrl_relativeWithoutLeadingSlash() {
        val locationUrl = "http://192.168.0.21:2870/dmr.xml"
        val controlUrl = "control/AVTransport"
        val resolved = SsdpDiscovery.resolveControlUrl(locationUrl, controlUrl)

        assertEquals("http://192.168.0.21:2870/control/AVTransport", resolved)
    }

    @Test
    fun testResolveControlUrl_relativeWithLeadingSlash() {
        val locationUrl = "http://192.168.0.21:2870/dmr.xml"
        val controlUrl = "/control/AVTransport"
        val resolved = SsdpDiscovery.resolveControlUrl(locationUrl, controlUrl)

        assertEquals("http://192.168.0.21:2870/control/AVTransport", resolved)
    }

    @Test
    fun testResolveControlUrl_absoluteUrlUnchanged() {
        val locationUrl = "http://192.168.0.21:2870/dmr.xml"
        val absoluteUrl = "http://192.168.0.21:2870/control/AVTransport"
        val resolved = SsdpDiscovery.resolveControlUrl(locationUrl, absoluteUrl)

        assertEquals(absoluteUrl, resolved)
    }

    @Test
    fun testResolveControlUrl_omittedPortDoesNotInjectMinusOne() {
        val locationUrl = "http://192.168.0.21/dmr.xml"
        val controlUrl = "control/AVTransport"
        val resolved = SsdpDiscovery.resolveControlUrl(locationUrl, controlUrl)

        assertFalse("Must never inject :-1 in URL", resolved.contains(":-1"))
        assertEquals("http://192.168.0.21/control/AVTransport", resolved)
    }

    @Test
    fun `GetMute parsea respuestas booleanas UPnP y SetMute arma SOAP correcto`() {
        assertEquals(true, DlnaController.parseMute("1"))
        assertEquals(true, DlnaController.parseMute(" true "))
        assertEquals(false, DlnaController.parseMute("0"))
        assertEquals(false, DlnaController.parseMute("False"))
        assertNull(DlnaController.parseMute("NOT_IMPLEMENTED"))

        val muteBody = DlnaController.muteActionBody(true)
        assertTrue("<u:SetMute xmlns:u=\"${DlnaController.RENDERING_CONTROL_NS}\">" in muteBody)
        assertTrue("<Channel>Master</Channel><DesiredMute>1</DesiredMute>" in muteBody)
        assertTrue("<DesiredMute>0</DesiredMute>" in DlnaController.muteActionBody(false))
    }
}
