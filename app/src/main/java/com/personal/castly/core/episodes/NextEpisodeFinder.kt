package com.personal.castly.core.episodes

import com.personal.castly.data.settings.AppSettings
import java.net.URI
import java.net.URLDecoder
import java.text.Normalizer
import java.util.Locale

/**
 * Encuentra, entre los links de la página de un capítulo, el del capítulo siguiente. No tiene reglas
 * por sitio (los dominios cambian seguido): compara el número de episodio de la dirección
 * ("1x05" -> "1x06", "episodio-5" -> "episodio-6") y mira los botones "Siguiente episodio".
 *
 * Ante la duda devuelve null: es mejor no seguir que mandarle al TV otra cosa.
 */
object NextEpisodeFinder {

    /** Un link de la página. [hint] junta title, aria-label, class e id. */
    data class Link(val href: String, val text: String = "", val rel: String = "", val hint: String = "")

    /** [stem] es la dirección hasta el número: tiene que ser igual en los dos capítulos de una serie. */
    private data class Episode(val stem: String, val season: Int?, val number: Int, val strong: Boolean)

    fun find(pageUrl: String, links: List<Link>): String? {
        val site = AppSettings.normalizeSiteHost(pageUrl) ?: return null
        val page = address(pageUrl) ?: return null
        val current = episodeOf(page)
        val candidates = links.mapNotNull { link ->
            if (!link.href.startsWith("http", ignoreCase = true)) return@mapNotNull null
            if (AppSettings.normalizeSiteHost(link.href) != site) return@mapNotNull null
            val address = address(link.href)?.takeIf { it != page } ?: return@mapNotNull null
            Candidate(link, episodeOf(address))
        }

        if (current != null) {
            val numbered = candidates.filter { c ->
                val e = c.episode ?: return@filter false
                e.stem == current.stem && e.strong == current.strong && (e.season == null) == (current.season == null) &&
                    // Un número suelto al final puede ser cualquier cosa ("rocky-2"): tiene que decir que es el siguiente
                    (current.strong || c.saysNext)
            }
            numbered.firstOrNull { it.episode!!.season == current.season && it.episode.number == current.number + 1 }
                ?.let { return it.link.href }
            if (current.season != null) {
                numbered.firstOrNull { it.episode!!.season == current.season + 1 && it.episode.number == 1 }
                    ?.let { return it.link.href }
            }
        }

        val forward = candidates.filterNot { c ->
            val e = c.episode
            c.saysPrevious || (e != null && current != null && e.stem == current.stem && !isAfter(e, current))
        }
        forward.firstOrNull { it.saysNextEpisode }?.let { return it.link.href }
        // Un "Siguiente" a secas puede ser la próxima nota o película: solo entre páginas de capítulos
        if (current?.strong != true) return null
        return forward.firstOrNull { it.saysNext && it.episode?.strong == true }?.link?.href
    }

    private class Candidate(val link: Link, val episode: Episode?) {
        private val text = plain(link.text)
        private val label = plain("${link.text} ${link.hint}")
        val saysPrevious = PREVIOUS.containsMatchIn(label)
        val saysNextEpisode = !saysPrevious && NEXT_EPISODE.containsMatchIn(label)
        val saysNext = !saysPrevious &&
            (saysNextEpisode || NEXT_ALONE.matches(text.trim()) || NEXT_HINT.containsMatchIn(plain(link.hint)) ||
                link.rel.lowercase(Locale.ROOT).split(' ').contains("next"))
    }

    private fun isAfter(a: Episode, b: Episode): Boolean {
        val seasonA = a.season ?: 0
        val seasonB = b.season ?: 0
        return seasonA > seasonB || (seasonA == seasonB && a.number > b.number)
    }

    private fun episodeOf(address: String): Episode? {
        for (pattern in SEASON_AND_EPISODE) {
            val m = pattern.find(address) ?: continue
            return Episode(address.substring(0, m.range.first), m.groupValues[1].toInt(), m.groupValues[2].toInt(), strong = true)
        }
        BY_ID.find(address)?.let { m ->
            val (id, season, number) = m.destructured
            if (!(id.length == 4 && (id.startsWith("19") || id.startsWith("20")))) { // /2026/12/05 es una fecha
                return Episode(address.substring(0, m.range.first) + id, season.toInt(), number.toInt(), strong = true)
            }
        }
        EPISODE.find(address)?.let { m ->
            return Episode(address.substring(0, m.range.first), null, m.groupValues[1].toInt(), strong = true)
        }
        TRAILING_NUMBER.find(address)?.let { m ->
            val stem = address.substring(0, m.range.first)
            val number = m.groupValues[1].toInt()
            if (number < 1900 && !PAGINATION.containsMatchIn(stem)) return Episode(stem, null, number, strong = false)
        }
        return null
    }

    /** Dirección comparable: sitio + ruta + parámetros, sin acentos, mayúsculas, "www" ni barra final. */
    private fun address(url: String): String? {
        val uri = runCatching { URI(url.trim().substringBefore('#').replace(" ", "%20")) }.getOrNull() ?: return null
        val site = AppSettings.normalizeSiteHost(uri.host) ?: return null
        val query = uri.rawQuery?.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
        val raw = uri.rawPath.orEmpty().trimEnd('/') + query
        val decoded = runCatching { URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrDefault(raw)
        return plain(site + decoded)
    }

    private fun plain(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFD).replace(ACCENTS, "").lowercase(Locale.ROOT)

    private val ACCENTS = Regex("""\p{M}+""")

    private const val EPISODE_WORD = "(?:episodes?|episodios?|capitulos?|chapters?|caps?|ep|e)"
    private val SEASON_AND_EPISODE = listOf(
        Regex("""(?<![a-z0-9])(?:seasons?|temporadas?|temp|t|s)[-_/=]?(\d{1,2})[-_/&.]*(?:x|$EPISODE_WORD)[-_/=]?(\d{1,4})(?!\d)"""),
        Regex("""(?<![a-z0-9])(\d{1,2})x(\d{1,4})(?![a-z0-9])""")
    )
    /** /tv/1399/1/5 o /ver/1399-1-5: id de la serie, temporada y capítulo. */
    private val BY_ID = Regex("""(?<=/)(\d{2,9})[/-](\d{1,2})[/-](\d{1,4})$""")
    private val EPISODE = Regex("""(?<![a-z0-9])$EPISODE_WORD[-_/=]?(\d{1,4})(?!\d)""")
    private val TRAILING_NUMBER = Regex("""[-_/](\d{1,4})$""")
    private val PAGINATION = Regex("""(?:^|[-_/])(?:page|pagina|pag|p)$""")

    private val NEXT_EPISODE = Regex(
        """\b(?:siguiente|proximo|next|sig)\W{0,3}(?:episodio|capitulo|cap|episode|ep)\b|\b(?:episodio|capitulo)\W{0,3}(?:siguiente|proximo)\b"""
    )
    private val NEXT_ALONE = Regex("""\W*(?:siguiente|proximo|next|sig)\W*""")
    private val NEXT_HINT = Regex("""(?<![a-z])(?:siguiente|next|nextep|nxt?)(?![a-z])""")
    private val PREVIOUS = Regex("""\b(?:anterior|previo|previous|prev)\b""")
}
