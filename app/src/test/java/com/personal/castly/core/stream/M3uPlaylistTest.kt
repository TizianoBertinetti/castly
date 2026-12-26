package com.personal.castly.core.stream

import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.data.iptv.IptvStore
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class M3uPlaylistTest {

    private var tempDir: java.io.File? = null

    @After
    fun tearDown() {
        IptvStore.initForTest(null)
        tempDir?.deleteRecursively()
        tempDir = null
    }

    @Test
    fun parseaAtributosComasEnComillasExtGrpVlcOptYToVideoUrl() {
        val raw = """
            #EXTM3U
            #EXTINF:-1 tvg-name="Canal Uno" tvg-logo="https://cdn.ejemplo.com/uno.png" group-title="Noticias, Vivo",Canal 1, HD
            #EXTVLCOPT:http-user-agent=PlayerTV/2.0
            #EXTVLCOPT:http-referrer=https://portal.ejemplo.com/
            https://stream.ejemplo.com/uno/index.m3u8

            #EXTINF:-1,Canal Dos
            #EXTGRP:Deportes
            https://stream.ejemplo.com/live/204
        """.trimIndent()

        val result = M3uPlaylist.parse(raw)
        assertTrue(result is M3uPlaylist.ParseResult.Success)
        val channels = (result as M3uPlaylist.ParseResult.Success).channels
        assertEquals(2, channels.size)

        val ch1 = channels[0]
        assertEquals("Canal 1, HD", ch1.name)
        assertEquals("Noticias, Vivo", ch1.group)
        assertEquals("https://cdn.ejemplo.com/uno.png", ch1.logoUrl)
        assertEquals("PlayerTV/2.0", ch1.userAgent)
        assertEquals("https://portal.ejemplo.com/", ch1.referer)

        val video1 = ch1.toVideoUrl()
        assertEquals(StreamType.HLS, video1.type)
        assertEquals("PlayerTV/2.0", video1.headers["User-Agent"])
        assertEquals("https://portal.ejemplo.com/", video1.headers["Referer"])

        val ch2 = channels[1]
        assertEquals("Canal Dos", ch2.name)
        assertEquals("Deportes", ch2.group)
        assertEquals(StreamType.UNKNOWN, ch2.toVideoUrl().type)
    }

    @Test
    fun parseaKodiPipeHeadersYUrlsRelativas() {
        val raw = """
            #EXTM3U
            #EXTINF:-1 tvg-name="Desde Atributo",
            canales/vivo.m3u8|User-Agent=Mi%20Reproductor%2F1.0&Referer=https%3A%2F%2Forigen.ejemplo.com%2F
        """.trimIndent()

        val result = M3uPlaylist.parse(raw, baseUrl = "https://tv.ejemplo.com/listas/base.m3u")
        val channels = (result as M3uPlaylist.ParseResult.Success).channels
        assertEquals(1, channels.size)
        val ch = channels.first()
        assertEquals("Desde Atributo", ch.name)
        assertEquals("https://tv.ejemplo.com/listas/canales/vivo.m3u8", ch.url)
        assertEquals("Mi Reproductor/1.0", ch.userAgent)
        assertEquals("https://origen.ejemplo.com/", ch.referer)
    }

    @Test
    fun rechazaUrlsPrivadasYEsquemasInsegurosYNoDuplica() {
        val raw = """
            #EXTM3U
            #EXTINF:-1,Localhost
            http://127.0.0.1:8080/live.m3u8
            #EXTINF:-1,Red Lan
            http://192.168.1.50/stream.ts
            #EXTINF:-1,Archivo
            file:///etc/passwd
            #EXTINF:-1 tvg-logo="http://10.0.0.5/logo.png",Canal Publico
            https://cdn.ejemplo.org/canal.m3u8
            #EXTINF:-1,Duplicado
            https://cdn.ejemplo.org/canal.m3u8
        """.trimIndent()

        val result = M3uPlaylist.parse(raw)
        val channels = (result as M3uPlaylist.ParseResult.Success).channels
        assertEquals(1, channels.size)
        assertEquals("Canal Publico", channels[0].name)
        assertNull(channels[0].logoUrl)
    }

    @Test
    fun distingueStreamHlsSimpleDeListaDeCanales() {
        val hlsMedia = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXTINF:6.0,
            https://cdn.ejemplo.com/seg0.ts
        """.trimIndent()

        val hlsMaster = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=1280x720
            https://cdn.ejemplo.com/720p.m3u8
        """.trimIndent()

        assertEquals(M3uPlaylist.ParseResult.IsSingleHlsStream, M3uPlaylist.parse(hlsMedia))
        assertEquals(M3uPlaylist.ParseResult.IsSingleHlsStream, M3uPlaylist.parse(hlsMaster))
    }

    @Test
    fun iptvStorePersisteEnDiscoYRecargaFavoritosYActualiza() {
        val dir = Files.createTempDirectory("castly-iptv-test").toFile().also { tempDir = it }
        IptvStore.initForTest(dir)

        val rawV1 = """
            #EXTM3U
            #EXTINF:-1 group-title="Cine",Cine Clasico
            https://cdn.ejemplo.net/cine.m3u8
        """.trimIndent()

        val imp = IptvStore.importFromUrl(
            url = "https://listas.ejemplo.net/tv.m3u",
            customName = "Mi Lista"
        ) { u -> rawV1 to u }

        assertTrue(imp is IptvStore.ImportResult.Success)
        val pl = (imp as IptvStore.ImportResult.Success).playlist
        assertEquals("Mi Lista", pl.name)
        assertEquals(1, pl.channels.size)
        assertTrue(IptvStore.toggleFavorite("https://cdn.ejemplo.net/cine.m3u8"))
        IptvStore.flushForTest()

        // Reapertura desde disco simulando reinicio de la app
        IptvStore.initForTest(dir)
        assertEquals(1, IptvStore.playlists.value.size)
        assertEquals("Cine Clasico", IptvStore.playlists.value.first().channels.first().name)
        assertTrue("https://cdn.ejemplo.net/cine.m3u8" in IptvStore.favoriteUrls.value)

        // Actualización de la lista remota conservando el id
        val rawV2 = """
            #EXTM3U
            #EXTINF:-1,Cine Clasico
            https://cdn.ejemplo.net/cine.m3u8
            #EXTINF:-1,Noticias 24h
            https://cdn.ejemplo.net/noticias.m3u8
        """.trimIndent()
        val refreshed = IptvStore.refreshPlaylist(pl.id) { u -> rawV2 to u }
        assertTrue(refreshed is IptvStore.ImportResult.Success)
        assertEquals(pl.id, (refreshed as IptvStore.ImportResult.Success).playlist.id)
        assertEquals(2, IptvStore.playlists.value.first().channels.size)

        // Quitar favorito y eliminar lista
        assertFalse(IptvStore.toggleFavorite("https://cdn.ejemplo.net/cine.m3u8"))
        IptvStore.deletePlaylist(pl.id)
        IptvStore.flushForTest()

        IptvStore.initForTest(dir)
        assertTrue(IptvStore.playlists.value.isEmpty())
        assertTrue(IptvStore.favoriteUrls.value.isEmpty())
    }

    @Test
    fun iptvStoreCargaPerezosaHastaEnsureLoaded() {
        val dir = Files.createTempDirectory("castly-iptv-lazy").toFile().also { tempDir = it }
        IptvStore.initForTest(dir)
        val raw = """
            #EXTM3U
            #EXTINF:-1,Canal Lazy
            https://cdn.ejemplo.net/lazy.m3u8
        """.trimIndent()
        val res = IptvStore.importFromUrl("https://listas.ejemplo.net/lazy.m3u", "Lista Lazy") { u -> raw to u }
        assertTrue(res is IptvStore.ImportResult.Success)
        assertTrue(IptvStore.toggleFavorite("https://cdn.ejemplo.net/lazy.m3u8"))
        IptvStore.flushForTest()

        IptvStore.initForTest(dir, lazy = true)
        assertTrue("antes de ensureLoaded no debe haber listas en RAM", IptvStore.playlists.value.isEmpty())
        assertTrue("antes de ensureLoaded no debe haber favoritos en RAM", IptvStore.favoriteUrls.value.isEmpty())

        IptvStore.ensureLoaded()
        IptvStore.flushForTest()
        assertEquals(1, IptvStore.playlists.value.size)
        assertEquals("Lista Lazy", IptvStore.playlists.value.first().name)
        assertTrue("https://cdn.ejemplo.net/lazy.m3u8" in IptvStore.favoriteUrls.value)
    }

    @Test
    fun guardaLaUrlFinalParaLasRutasRelativasAlReabrir() {
        val dir = Files.createTempDirectory("iptv").toFile().also { tempDir = it }
        IptvStore.initForTest(dir)
        val res = IptvStore.importFromUrl("https://listas.ejemplo.net/tv.m3u", "Redirigida") { _ ->
            "#EXTM3U\n#EXTINF:-1,Uno\ncanales/uno.m3u8\n" to "https://cdn.otro.example/x/tv.m3u"
        }
        assertTrue(res is IptvStore.ImportResult.Success)
        IptvStore.flushForTest()
        IptvStore.initForTest(dir)
        assertEquals("https://cdn.otro.example/x/canales/uno.m3u8", IptvStore.playlists.value.single().channels.single().url)
    }

    @Test
    fun dosListasLocalesConElMismoNombreYDistintoContenidoEntranLasDos() {
        val dir = Files.createTempDirectory("iptv").toFile().also { tempDir = it }
        IptvStore.initForTest(dir)
        fun saved(channel: String) = IptvStore.Saved("playlist.m3u", null, "#EXTM3U\n#EXTINF:-1,$channel\nhttps://cdn.ejemplo.net/$channel.m3u8\n")
        assertEquals(1, IptvStore.merge(listOf(saved("uno"))))
        assertEquals(1, IptvStore.merge(listOf(saved("dos"))))
        assertEquals("la misma no se duplica", 0, IptvStore.merge(listOf(saved("dos"))))
        assertEquals(2, IptvStore.playlists.value.size)
    }

    @Test
    fun aceptaLasVariantesDeCabecerasYPoneNombreAlQueNoTiene() {
        fun channel(info: String, url: String = "https://cdn.ejemplo.net/tv/canal-7.m3u8?x=1") =
            (M3uPlaylist.parse("#EXTM3U\n$info\n$url\n#EXTINF:-1,Otro\nhttps://cdn.ejemplo.net/otro.m3u8\n") as M3uPlaylist.ParseResult.Success).channels.first()
        for (key in listOf("http-user-agent", "user-agent")) assertEquals(key, "UA", channel("#EXTINF:-1 $key=\"UA\",Uno").userAgent)
        for (key in listOf("http-referrer", "http-referer", "referrer", "referer")) {
            assertEquals(key, "https://r.ejemplo.net", channel("#EXTINF:-1 $key=\"https://r.ejemplo.net\",Uno").referer)
        }
        assertEquals("Del tvg", channel("#EXTINF:-1 tvg-name=\"Del tvg\",").name)
        assertEquals("canal-7", channel("#EXTINF:-1,").name)
        assertEquals("cdn.ejemplo.net", channel("#EXTINF:-1,", "https://cdn.ejemplo.net/").name)
        // Lo de un canal no se le pega al siguiente
        val next = (M3uPlaylist.parse("#EXTM3U\n#EXTINF:-1 user-agent=\"UA\" group-title=\"G\",Uno\nhttps://cdn.ejemplo.net/1.m3u8\nhttps://cdn.ejemplo.net/2.m3u8\n") as M3uPlaylist.ParseResult.Success).channels[1]
        assertEquals(listOf("2", null, null), listOf(next.name, next.userAgent, next.group))
    }
}
