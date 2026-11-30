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
    }

    @Test
    fun `nada de la red local, del celular ni esquemas raros`() {
        for (url in listOf(
            "http://192.168.0.1/admin", "http://10.0.0.5/x.m3u8", "http://172.20.1.1/a.mp4", "http://127.0.0.1:8080/",
            "http://localhost/x", "http://169.254.169.254/latest", "http://[::1]/x", "http://router.local/x",
            "file:///sdcard/x.mp4", "content://algo", "javascript:alert(1)", "no es una url",
        )) assertFalse(url, ok(url))
    }
}
