package com.personal.castly.core.episodes

import com.personal.castly.core.episodes.NextEpisodeFinder.Link
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NextEpisodeFinderTest {

    private fun next(page: String, vararg links: Link) = NextEpisodeFinder.find(page, links.toList())
    private fun links(vararg hrefs: String) = hrefs.map { Link(it) }.toTypedArray()
    private val s = "https://series.example"

    @Test
    fun followsTheEpisodeNumberInEveryCommonFormat() {
        val cases = listOf(
            "/ver/la-serie-1x05" to "/ver/la-serie-1x06",
            "/ver/la-serie-1x05-el-viaje/" to "/ver/la-serie-1x06-la-vuelta/",
            "/serie/temporada-1/capitulo-9" to "/serie/temporada-1/capitulo-10",
            "/serie/temporada-1-episodio-5" to "/serie/temporada-1-episodio-6",
            "/serie/cap%C3%ADtulo-5" to "/serie/cap%C3%ADtulo-6",
            "/show/s01e05" to "/show/s01e06",
            "/watch?id=77&season=2&episode=3" to "/watch?id=77&season=2&episode=4",
            "/watch/show?ep=12" to "/watch/show?ep=13",
            "/tv/1399/1/5" to "/tv/1399/1/6",
            "/tv/1399-1-5" to "/tv/1399-1-6"
        )
        for ((page, expected) in cases) {
            assertEquals(page, s + expected, next(s + page, *links("$s/", s + page, s + expected)))
        }
    }

    @Test
    fun picksTheNextOneFromTheFullListAndNotThePreviousOrAnotherSeries() {
        val list = (1..12).map { "$s/ver/la-serie-1x%02d".format(it) } + "$s/ver/otra-serie-1x06"
        assertEquals("$s/ver/la-serie-1x06", next("$s/ver/la-serie-1x05", *links(*list.reversed().toTypedArray())))
    }

    @Test
    fun atTheEndOfASeasonGoesToTheNextSeasonAndAtTheEndOfTheSeriesStops() {
        assertEquals("$s/x/2x01", next("$s/x/1x10", *links("$s/x/1x09", "$s/x/1x01", "$s/x/2x02", "$s/x/2x01")))
        assertNull(next("$s/x/2x10", *links("$s/x/2x09", "$s/x/1x01", "$s/x/2x01")))
    }

    @Test
    fun usesTheNextEpisodeButtonWhenTheAddressHasNoNumber() {
        assertEquals("$s/v/def", next("$s/v/abc", Link("$s/v/zzz", "Episodio anterior"), Link("$s/v/def", "Siguiente episodio »")))
        assertEquals("$s/v/def", next("$s/v/abc", Link("$s/v/def", "", hint = "btn Next Episode")))
    }

    @Test
    fun plainNextOnlyCountsBetweenEpisodes() {
        assertEquals("$s/b/episodio-1-piloto", next("$s/a/episodio-9", Link("$s/b/episodio-1-piloto", "Siguiente")))
        assertNull("la próxima película no es un capítulo", next("$s/peliculas/alien", Link("$s/peliculas/rocky", "Siguiente", rel = "next")))
        assertNull(next("$s/a/episodio-9", Link("$s/noticias", "Siguiente")))
    }

    @Test
    fun aLooseNumberAtTheEndNeedsToSayNext() {
        assertNull("no pasar de Rocky 2 a Rocky 3", next("$s/rocky-2", Link("$s/rocky-3", "Rocky III")))
        assertEquals("$s/ver/anime-13", next("$s/ver/anime-12", Link("$s/ver/anime-13", "", hint = "fa CapNvNx next")))
        assertNull("la página 2 de un listado no es un capítulo", next("$s/series/page/1", Link("$s/series/page/2", "Siguiente", rel = "next")))
        assertNull("una fecha no es un capítulo", next("$s/2026/12/05", *links("$s/2026/12/06")))
    }

    @Test
    fun ignoresOtherSitesOddSchemesAndTheSamePage() {
        assertNull(next("$s/x/1x05", *links("https://publicidad.example/x/1x06", "javascript:void(0)", "$s/x/1x05#comentarios")))
        assertNull(next("$s/x/1x05", Link("$s/x/1x04", "Siguiente episodio")))
        assertEquals("https://www.series.example/x/1x06", next("$s/x/1x05", *links("https://www.series.example/x/1x06")))
    }

    @Test
    fun brokenInputDoesNotThrow() {
        assertNull(next("", *links("$s/x/1x06")))
        assertNull(next("$s/x/1x05", Link("http://[mal"), Link("https://series.example/%zz/1x06")))
    }
}
