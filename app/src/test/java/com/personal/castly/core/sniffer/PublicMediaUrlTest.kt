package com.personal.castly.core.sniffer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PublicMediaUrlTest {
    private fun ok(url: String) = VideoSnifferClient.isPublicMediaUrl(url)

    @Test
    fun `los videos de Internet pasan`() {
        assertTrue(ok("https://cdn.ejemplo.com/hls/index.m3u8"))
        assertTrue(ok("http://8.8.8.8/v.mp4"))
        assertTrue(ok("wss://stream.ejemplo.tv/ts"))
        assertTrue(ok("https://[2001:4860:4860::8888]/v.mp4"))
        // Subdominios con '_' y queries con |, [], {}, ^ de CDNs reales (B4-28)
        assertTrue(ok("https://cdn_01.ejemplo.com/v.m3u8?a=1|2&b=[3]&c={4}^5"))
        assertTrue(ok("HTTPS://CDN.EJEMPLO.COM/v.mp4?k={v}"))
        assertTrue(ok("WSS://ws_01.ejemplo.tv/live?tok=a|b"))
    }

    @Test
    fun `nada de la red local, del celular ni esquemas raros`() {
        for (url in listOf(
            "http://192.168.0.1/admin", "http://10.0.0.5/x.m3u8", "http://172.20.1.1/a.mp4", "http://127.0.0.1:8080/",
            "http://localhost/x", "http://localhost./x.mp4", "http://169.254.169.254/latest", "http://100.64.0.1/x.mp4",
            "http://[::1]/x", "http://[0:0:0:0:0:0:0:1]/x.m3u8", "http://[0:0:0:0:0:ffff:127.0.0.1]/x.m3u8",
            "http://[0:0:0:0:0:ffff:7f00:1]/x.m3u8", "http://[fd12::1]/x.m3u8", "http://[fe80::1%25wlan0]/x.m3u8",
            "http://2130706433/x.mp4", "http://0x7f000001/x.mp4", "http://0177.0.0.1/x.mp4", "http://127.1/x.mp4",
            "http://999.0.0.1/x.mp4", "http://router.local/x",
            "file:///sdcard/x.mp4", "content://algo", "javascript:alert(1)", "no es una url",
        )) assertFalse(url, ok(url))
    }
}
