package com.personal.castly.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Empirical Stress Test Harness & Adversarial Challenge Suite
 * for DlnaController and SsdpDiscovery.
 *
 * Authored by teamwork_preview_challenger_m3_1.
 */
class DlnaStressTest {

    // =========================================================================
    // 1. XML ESCAPING ADVERSARIAL STRESS TESTS
    // =========================================================================

    @Test
    fun testEscapeXml_boundaryNullAndEmpty() {
        assertEquals("", DlnaController.escapeXml(null))
        assertEquals("", DlnaController.escapeXml(""))
    }

    @Test
    fun testEscapeXml_allXmlMetaCharactersIndividual() {
        assertEquals("&amp;", DlnaController.escapeXml("&"))
        assertEquals("&lt;", DlnaController.escapeXml("<"))
        assertEquals("&gt;", DlnaController.escapeXml(">"))
        assertEquals("&quot;", DlnaController.escapeXml("\""))
        assertEquals("&apos;", DlnaController.escapeXml("'"))
    }

    @Test
    fun testEscapeXml_consecutiveSpecialCharacters() {
        val input = "&&&&<<<<>>>>\"\"\"\"''''"
        val expected = "&amp;&amp;&amp;&amp;&lt;&lt;&lt;&lt;&gt;&gt;&gt;&gt;&quot;&quot;&quot;&quot;&apos;&apos;&apos;&apos;"
        assertEquals(expected, DlnaController.escapeXml(input))
    }

    @Test
    fun testEscapeXml_preservesMultilingualUnicode() {
        // Spanish with accents & punctuation
        val spanish = "Película: ¡El Niño, La Niña y el Pingüino! ¿Cómo estás?"
        assertEquals(spanish, DlnaController.escapeXml(spanish))

        // CJK characters (Japanese, Chinese, Korean)
        val cjk = "東京タワー 映画 / 卧虎藏龙 / 기생충"
        assertEquals(cjk, DlnaController.escapeXml(cjk))

        // Cyrillic
        val cyrillic = "Броненосец Потёмкин"
        assertEquals(cyrillic, DlnaController.escapeXml(cyrillic))

        // Arabic (RTL)
        val arabic = "فيلم وثائقي رائع"
        assertEquals(arabic, DlnaController.escapeXml(arabic))

        // Hebrew
        val hebrew = "סרט תיעודי"
        assertEquals(hebrew, DlnaController.escapeXml(hebrew))

        // Emojis & Extended Unicode
        val emojis = "🎬🍿 Movie 🚀 ✨ 🎉"
        assertEquals(emojis, DlnaController.escapeXml(emojis))

        // Currency and symbols
        val symbols = "€100 / $50 / £20 / ¥1000 / © ® ™ • —"
        assertEquals(symbols, DlnaController.escapeXml(symbols))
    }

    @Test
    fun testEscapeXml_mixedUnicodeAndXmlEntities() {
        val mixed = "🎬 <Película>: \"El Niño\" & 'Amigos' (100% éxito)"
        val expected = "🎬 &lt;Película&gt;: &quot;El Niño&quot; &amp; &apos;Amigos&apos; (100% éxito)"
        assertEquals(expected, DlnaController.escapeXml(mixed))
    }

    @Test
    fun testEscapeXml_doubleEscapeForPreEscapedEntities() {
        // Level 2 escaping: pre-existing XML entities must be escaped so outer XML parser doesn't swallow them
        val preEscaped = "&amp; &lt; &gt; &quot; &apos;"
        val expected = "&amp;amp; &amp;lt; &amp;gt; &amp;quot; &amp;apos;"
        assertEquals(expected, DlnaController.escapeXml(preEscaped))
    }

    @Test
    fun testEscapeXml_whitespaceAndControlCharacters() {
        val whitespace = "Line 1\nLine 2\r\nLine 3\tTabbed   Spaces"
        assertEquals(whitespace, DlnaController.escapeXml(whitespace))
    }

    // =========================================================================
    // 2. DIDL-LITE XML GENERATION & VALIDITY ORACLE
    // =========================================================================

    private fun parseXml(xmlString: String): org.w3c.dom.Document {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = true
        val builder = factory.newDocumentBuilder()
        return builder.parse(InputSource(StringReader(xmlString)))
    }

    @Test
    fun testBuildDidlLite_mp4GeneratesValidXmlDocument() {
        val title = "Big Buck Bunny 4K (Ultra HD)"
        val videoUrl = "http://192.168.0.64:8080/stream?id=42&auth=token123"
        val didl = DlnaController.buildDidlLite(title, videoUrl, "video/mp4")

        // XML Oracle: Verify DocumentBuilder parses it without syntax error
        val doc = parseXml(didl)
        val root = doc.documentElement

        assertEquals("DIDL-Lite", root.localName)
        assertEquals("urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/", root.namespaceURI)

        val items = root.getElementsByTagName("item")
        assertEquals(1, items.length)
        val item = items.item(0) as org.w3c.dom.Element
        assertEquals("0", item.getAttribute("id"))
        assertEquals("-1", item.getAttribute("parentID"))
        assertEquals("1", item.getAttribute("restricted"))

        val titles = item.getElementsByTagNameNS("http://purl.org/dc/elements/1.1/", "title")
        assertEquals(1, titles.length)
        assertEquals(title, titles.item(0).textContent)

        val classes = item.getElementsByTagNameNS("urn:schemas-upnp-org:metadata-1-0/upnp/", "class")
        assertEquals(1, classes.length)
        assertEquals("object.item.videoItem", classes.item(0).textContent)

        val resElements = item.getElementsByTagName("res")
        assertEquals(1, resElements.length)
        val res = resElements.item(0) as org.w3c.dom.Element
        assertEquals(videoUrl, res.textContent)

        val expectedProtocolInfo = "http-get:*:video/mp4:DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
        assertEquals(expectedProtocolInfo, res.getAttribute("protocolInfo"))
    }

    @Test
    fun testBuildDidlLite_handlesAdversarialTitleAndUrl() {
        val adversarialTitle = "<Adversarial> \"Title\" & 'Symbols' / 🎬 ¿Qué tal?"
        val adversarialUrl = "http://192.168.0.64:8080/play.mp4?a=1&b=2&c=\"test\"&tag=<val>"
        val didl = DlnaController.buildDidlLite(adversarialTitle, adversarialUrl)

        // Must parse cleanly as valid XML
        val doc = parseXml(didl)
        val item = doc.getElementsByTagName("item").item(0) as org.w3c.dom.Element
        val titleNode = item.getElementsByTagNameNS("http://purl.org/dc/elements/1.1/", "title").item(0)
        val resNode = item.getElementsByTagName("res").item(0)

        assertEquals(adversarialTitle, titleNode.textContent)
        assertEquals(adversarialUrl, resNode.textContent)
    }

    @Test
    fun testBuildDidlLite_everyTsMimeCandidateIsValidXml() {
        for (mime in DlnaController.TS_MIME_TYPES) {
            val didl = DlnaController.buildDidlLite("Stream", "http://192.168.0.64:46000/stream.ts?id=1&t=2", mime, seekable = false)
            assertTrue(didl.contains("protocolInfo=\"http-get:*:$mime:*\""))
            assertNotNull(parseXml(didl))
        }
    }

    // =========================================================================
    // 3. SOAP ENVELOPE STRUCTURAL VALIDATION
    // =========================================================================

    @Test
    fun testBuildSoapEnvelope_parsesAsValidSoapDocument() {
        val actionBody = """
            <u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
              <InstanceID>0</InstanceID>
              <CurrentURI>http://192.168.0.64:8080/video.mp4</CurrentURI>
              <CurrentURIMetaData>&lt;DIDL-Lite/&gt;</CurrentURIMetaData>
            </u:SetAVTransportURI>
        """.trimIndent()

        val envelope = DlnaController.buildSoapEnvelope(actionBody)
        val doc = parseXml(envelope)

        assertEquals("Envelope", doc.documentElement.localName)
        assertEquals("http://schemas.xmlsoap.org/soap/envelope/", doc.documentElement.namespaceURI)
        assertEquals(
            "UPnP exige s:encodingStyle en el Envelope",
            "http://schemas.xmlsoap.org/soap/encoding/",
            doc.documentElement.getAttributeNS("http://schemas.xmlsoap.org/soap/envelope/", "encodingStyle")
        )

        val bodies = doc.documentElement.getElementsByTagNameNS("http://schemas.xmlsoap.org/soap/envelope/", "Body")
        assertEquals(1, bodies.length)

        val actions = (bodies.item(0) as org.w3c.dom.Element).getElementsByTagNameNS("urn:schemas-upnp-org:service:AVTransport:1", "SetAVTransportURI")
        assertEquals(1, actions.length)
    }

    // =========================================================================
    // 4. CONTROL URL RESOLUTION ADVERSARIAL STRESS TESTS
    // =========================================================================

    @Test
    fun testResolveControlUrl_relativeWithoutSlash() {
        val base = "http://192.168.0.21:2870/dmr.xml"
        val control = "control/AVTransport"
        assertEquals("http://192.168.0.21:2870/control/AVTransport", SsdpDiscovery.resolveControlUrl(base, control))
    }

    @Test
    fun testResolveControlUrl_relativeWithLeadingSlash() {
        val base = "http://192.168.0.21:2870/dmr.xml"
        val control = "/control/AVTransport"
        assertEquals("http://192.168.0.21:2870/control/AVTransport", SsdpDiscovery.resolveControlUrl(base, control))
    }

    @Test
    fun testResolveControlUrl_withLeadingAndTrailingWhitespace() {
        val base = "http://192.168.0.21:2870/dmr.xml"
        val control = "   control/AVTransport   "
        assertEquals("http://192.168.0.21:2870/control/AVTransport", SsdpDiscovery.resolveControlUrl(base, control))
    }

    @Test
    fun testResolveControlUrl_absoluteHttpAndHttps() {
        val base = "http://192.168.0.21:2870/dmr.xml"
        val absHttp = "http://192.168.0.21:2870/control/AVTransport"
        val absHttps = "https://192.168.0.21:8443/control/AVTransport"

        assertEquals(absHttp, SsdpDiscovery.resolveControlUrl(base, absHttp))
        assertEquals(absHttps, SsdpDiscovery.resolveControlUrl(base, absHttps))
    }

    @Test
    fun testResolveControlUrl_omittedPortNeverInjectsMinusOne() {
        // Base without explicit port (default port 80)
        val base = "http://192.168.0.21/dmr.xml"
        val controlRel = "control/AVTransport"
        val controlAbsSlash = "/control/AVTransport"

        val res1 = SsdpDiscovery.resolveControlUrl(base, controlRel)
        assertFalse("Must not inject :-1", res1.contains(":-1"))
        assertEquals("http://192.168.0.21/control/AVTransport", res1)

        val res2 = SsdpDiscovery.resolveControlUrl(base, controlAbsSlash)
        assertFalse("Must not inject :-1", res2.contains(":-1"))
        assertEquals("http://192.168.0.21/control/AVTransport", res2)
    }

    @Test
    fun testResolveControlUrl_emptyOrBlankControlUrlReturnsLocation() {
        val base = "http://192.168.0.21:2870/dmr.xml"
        assertEquals(base, SsdpDiscovery.resolveControlUrl(base, ""))
        assertEquals(base, SsdpDiscovery.resolveControlUrl(base, "   "))
    }

    @Test
    fun testResolveControlUrl_nestedSubpathLocation() {
        // Philips TV or custom UPnP device with nested descriptor path
        val base = "http://192.168.0.21:2870/upnp/desc.xml"
        
        // Relative with slash -> root of origin
        assertEquals("http://192.168.0.21:2870/control/AVTransport", SsdpDiscovery.resolveControlUrl(base, "/control/AVTransport"))
        
        // Relative without slash -> relative to /upnp/ directory per RFC 3986
        assertEquals("http://192.168.0.21:2870/upnp/control/AVTransport", SsdpDiscovery.resolveControlUrl(base, "control/AVTransport"))
    }
}
