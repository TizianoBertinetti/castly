package com.personal.castly.core.adblocker

import com.personal.castly.core.stream.lab.FixtureServer
import com.personal.castly.data.settings.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class AdBlockTest {

    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun parserAcceptsHostsAndDomainFormats() {
        assertEquals("ads.example.com", BlocklistParser.extractHostname("0.0.0.0 ads.example.com"))
        assertEquals("ads.example.com", BlocklistParser.extractHostname("127.0.0.1\tAds.Example.com  # comentario"))
        assertEquals("popads.net", BlocklistParser.extractHostname("popads.net"))
        assertEquals("x_y.cdn-1.net", BlocklistParser.extractHostname("  x_y.cdn-1.net  "))
    }

    @Test
    fun parserSkipsJunk() {
        listOf("# comentario", "", "   ", "0.0.0.0 localhost", "127.0.0.1", "10.0.0.1", "sinpunto",
            "-malo.com", "malo.com.", "con espacio raro/ruta.com", "ñandú.com").forEach {
            assertNull("'$it'", BlocklistParser.extractHostname(it))
        }
    }

    @Test
    fun parentDomainsAreBlockedUnlessAMoreSpecificWhitelistEntryWins() {
        val blocked = setOf("doubleclick.net", "adservice.google.com", "ads.cdn.example.com")
        val allowed = setOf("google.com", "example.com", "safe.ads.cdn.example.com")
        fun check(host: String) = AdBlockEngine.isBlocked(host, blocked, allowed)

        assertTrue(check("doubleclick.net"))
        assertTrue(check("x.y.doubleclick.net"))
        assertTrue("una entrada bloqueada gana sobre un padre en la whitelist", check("adservice.google.com"))
        assertFalse(check("www.google.com"))
        assertTrue(check("ads.cdn.example.com"))
        assertFalse("la whitelist más específica gana", check("safe.ads.cdn.example.com"))
        assertFalse(check("notdoubleclick.net"))
        assertFalse(
            "a igual especificidad gana la whitelist",
            AdBlockEngine.isBlocked("akamaized.net", setOf("akamaized.net"), setOf("akamaized.net"))
        )
        assertTrue(
            "un subdominio bloqueado más específico sigue ganando",
            AdBlockEngine.isBlocked("ads.akamaized.net", setOf("ads.akamaized.net"), setOf("akamaized.net"))
        )
    }

    @Test
    fun sortedDomainSetMatchesSetBehaviorAcrossPrecedenceAndEmptyCases() {
        val empty = AdBlockEngine.SortedDomainSet.EMPTY
        assertEquals(0, empty.size)
        assertFalse("google.com" in empty)
        assertFalse(AdBlockEngine.isBlocked("ads.example.com", empty, emptySet()))

        val domains = listOf("ads.cdn.example.com", "doubleclick.net", "adservice.google.com", "akamaized.net")
        val compact = AdBlockEngine.SortedDomainSet.from(domains)
        val allowed = setOf("google.com", "example.com", "safe.ads.cdn.example.com", "akamaized.net")
        assertEquals(domains.size, compact.size)

        assertTrue(AdBlockEngine.isBlocked("doubleclick.net", compact, allowed))
        assertTrue(AdBlockEngine.isBlocked("x.y.doubleclick.net", compact, allowed))
        assertTrue(AdBlockEngine.isBlocked("adservice.google.com", compact, allowed))
        assertFalse(AdBlockEngine.isBlocked("www.google.com", compact, allowed))
        assertTrue(AdBlockEngine.isBlocked("ads.cdn.example.com", compact, allowed))
        assertFalse(AdBlockEngine.isBlocked("safe.ads.cdn.example.com", compact, allowed))
        assertFalse(AdBlockEngine.isBlocked("akamaized.net", compact, allowed))
        assertFalse(AdBlockEngine.isBlocked("notdoubleclick.net", compact, allowed))
    }

    // ── Lista descargada ────────────────────────────────────────────────────

    private val bigList = (1..1_500).joinToString("\n", prefix = "# HaGeZi\n") { "ad$it.example.net" }

    private fun withList(status: Int, body: String, block: (RemoteBlocklist, File, FixtureServer) -> Unit) {
        FixtureServer(tmp.root).use { server ->
            server.override = { FixtureServer.Response(status, body.toByteArray(), "text/plain") }
            val file = File(tmp.root, "adblock/lista.txt")
            block(RemoteBlocklist(file, server.baseUrl + "lista.txt"), file, server)
        }
    }

    @Test
    fun downloadSavesTheList() = withList(200, bigList) { list, file, _ ->
        assertTrue(list.isStale())
        assertEquals(1_500, list.download())
        assertTrue(file.isFile)
        assertFalse(list.isStale())
        assertEquals(1_500, BlocklistParser.parseFile(file).size)
    }

    @Test
    fun tooSmallOrFailedDownloadKeepsThePreviousCopy() {
        val file = File(tmp.root, "adblock/lista.txt").apply { parentFile!!.mkdirs(); writeText(bigList) }
        for ((status, body) in listOf(200 to "<html>error</html>", 500 to bigList)) {
            FixtureServer(tmp.root).use { server ->
                server.override = { FixtureServer.Response(status, body.toByteArray(), "text/plain") }
                try {
                    RemoteBlocklist(file, server.baseUrl + "lista.txt").download()
                    fail("debería fallar con HTTP $status")
                } catch (expected: IOException) {
                }
            }
            assertEquals(bigList, file.readText())
            val leftovers = file.parentFile!!.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
            assertTrue("no deben quedar temporales: $leftovers", leftovers.isEmpty())
        }
    }

    @Test
    fun staleAfterAWeek() = withList(200, bigList) { list, file, _ ->
        list.download()
        file.setLastModified(System.currentTimeMillis() - RemoteBlocklist.MAX_AGE_MS - 60_000)
        assertTrue(list.isStale())
    }

    @Test
    fun oversizedDownloadFailsKeepsPreviousCopyAndCleansTemp() {
        val file = File(tmp.root, "adblock/lista.txt").apply { parentFile!!.mkdirs(); writeText(bigList) }
        FixtureServer(tmp.root).use { server ->
            server.override = { FixtureServer.Response(200, bigList.toByteArray(), "text/plain") }
            try {
                RemoteBlocklist(file, server.baseUrl + "lista.txt", maxDownloadBytes = 256L).download()
                fail("debería fallar si la descarga supera maxDownloadBytes")
            } catch (_: IOException) {
            }
        }
        assertEquals(bigList, file.readText())
        val leftovers = file.parentFile!!.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue("no deben quedar temporales: $leftovers", leftovers.isEmpty())
    }

    /** Contra la lista real si hay copia local (se baja en el laboratorio); mide el tiempo de carga. */
    @Test
    fun parsesTheRealListFastEnough() {
        val real = File(System.getProperty("java.io.tmpdir"), "castly-hagezi-pro.txt")
        org.junit.Assume.assumeTrue(real.isFile)
        val start = System.nanoTime()
        val hosts = BlocklistParser.parseFile(real)
        val ms = (System.nanoTime() - start) / 1_000_000
        println("HaGeZi Pro: ${hosts.size} dominios en $ms ms")
        assertTrue("cargar la lista tardó $ms ms", ms < 10_000)
        assertTrue(hosts.size > 100_000)
        listOf("adsterra.com", "popads.net", "profitabledisplaynetwork.com").forEach { assertTrue(it, it in hosts) }
        listOf("google.com", "youtube.com", "cloudflare.com", "jsdelivr.net", "akamaized.net").forEach {
            assertFalse("no debería bloquear $it", AdBlockEngine.isBlocked(it, hosts, emptySet()))
        }
    }

    @Test
    fun fqdnWithTrailingDotIsNormalizedInIsBlocked() {
        val blocked = AdBlockEngine.SortedDomainSet.from(listOf("doubleclick.net"))
        assertTrue(AdBlockEngine.isBlocked("doubleclick.net.", blocked, emptySet()))
        assertTrue(AdBlockEngine.isBlocked("ads.DoubleClick.net.", blocked, emptySet()))
        assertFalse(AdBlockEngine.isBlocked("safe.doubleclick.net.", blocked, setOf("safe.doubleclick.net")))
    }

    @Test
    fun normalizeSiteHostAndPerSiteAdBlockPauseMatchExactAndSubdomains() {
        assertEquals("ejemplo.com", AppSettings.normalizeSiteHost("https://www.Ejemplo.com:8443/ver/1?x=2"))
        assertEquals("videos.example", AppSettings.normalizeSiteHost("m.videos.example/pelis"))
        assertEquals("sub.sitio.org", AppSettings.normalizeSiteHost("SUB.SITIO.ORG."))
        assertNull(AppSettings.normalizeSiteHost(null))
        assertNull(AppSettings.normalizeSiteHost("   "))
        assertNull(AppSettings.normalizeSiteHost("localhost"))
        assertNull(AppSettings.normalizeSiteHost("con espacios"))

        val paused = setOf("sitio-lento.com", "cdn.ejemplo.net")
        assertTrue(AppSettings.isSiteAdBlockPaused("https://www.sitio-lento.com/ver/1", paused))
        assertTrue(AppSettings.isSiteAdBlockPaused("https://player.sitio-lento.com/embed", paused))
        assertTrue(AppSettings.isSiteAdBlockPaused("https://cdn.ejemplo.net/a", paused))
        assertFalse(AppSettings.isSiteAdBlockPaused("https://ejemplo.net/a", paused))
        assertFalse(AppSettings.isSiteAdBlockPaused("https://nositio-lento.com/a", paused))
        assertFalse(AppSettings.isSiteAdBlockPaused(null, paused))

        AppSettings.clearAdBlockPausedSites()
        assertTrue(AppSettings.toggleAdBlockPausedSite("https://www.prueba.example.com/peli"))
        assertTrue(AppSettings.isSiteAdBlockPaused("https://embed.prueba.example.com/1"))
        assertFalse(AppSettings.toggleAdBlockPausedSite("https://embed.prueba.example.com/1"))
        assertFalse(AppSettings.isSiteAdBlockPaused("https://www.prueba.example.com/peli"))
    }
}
