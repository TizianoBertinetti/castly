package com.personal.castly.core.sniffer

import org.junit.Assert.assertEquals
import org.junit.Test

class BrowserIdentityTest {

    @Test
    fun removesWebViewMarks() {
        val webView = "Mozilla/5.0 (Linux; Android 14; moto g56 5G Build/U1TDS34.94-12-7-2; wv) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/131.0.6778.135 Mobile Safari/537.36"
        assertEquals(
            "Mozilla/5.0 (Linux; Android 14; moto g56 5G Build/U1TDS34.94-12-7-2) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.135 Mobile Safari/537.36",
            BrowserIdentity.chromeLike(webView)
        )
    }

    @Test
    fun chromeUaIsLeftAlone() {
        val chrome = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        assertEquals(chrome, BrowserIdentity.chromeLike(chrome))
    }
}
