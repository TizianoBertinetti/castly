package com.personal.castly.data.history

import com.personal.castly.core.sniffer.StreamType
import org.junit.Assert.assertEquals
import org.junit.Test

class CastHistoryTest {

    @Test
    fun `se guarda y se lee igual, aunque el título tenga tabs y saltos`() {
        val entries = listOf(
            CastHistoryEntry(
                title = "Película\tcon tab\ny salto \\ barra",
                pageUrl = "https://sitio.com/peli",
                streamUrl = "https://cdn.com/master.m3u8?a=1&b=2",
                type = StreamType.HLS,
                headers = mapOf("Referer" to "https://sitio.com/", "User-Agent" to "Mozilla/5.0 (X; Y)"),
                deviceName = "Philips 55PFL8008",
                castAtMs = 1_790_000_000_000
            ),
            CastHistoryEntry("Otro", null, "https://cdn.com/v.mp4", StreamType.MP4, emptyMap(), "Living", 5)
        )
        assertEquals(entries, CastHistory.decode(CastHistory.encode(entries)))
    }

    @Test
    fun `una línea rota no tira abajo el resto`() {
        val ok = CastHistory.encode(listOf(CastHistoryEntry("Bien", null, "u", StreamType.MP4, emptyMap(), "TV", 1)))
        assertEquals(listOf("Bien"), CastHistory.decode("basura sin campos\n$ok").map { it.title })
    }

    @Test
    fun `las cookies de historiales viejos no se cargan`() {
        val old = CastHistory.encode(listOf(
            CastHistoryEntry("Peli", null, "u", StreamType.HLS, mapOf("Referer" to "r", "Cookie" to "sesion=123"), "TV", 1)
        ))
        assertEquals(mapOf("Referer" to "r"), CastHistory.decode(old).single().headers)
    }
}
