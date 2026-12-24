package com.personal.castly.data.history

import android.content.Context
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.StreamChoice
import com.personal.castly.core.stream.convert.Conversion
import java.io.File
import java.net.URI
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Lo que se eligió para cada serie (audio, subtítulos, desfase y calidad), para que el capítulo
 * siguiente arranque igual. La serie se reconoce por el sitio y el título sin el número de capítulo.
 *
 * Un archivo de texto: una línea por serie, campos separados por tabulador, la última usada primero.
 */
object SeriesChoices {

    private const val FILE = "elecciones_por_serie.txt"
    private const val MAX_SERIES = 150
    private const val MIN_NAME = 3

    /** [tvHash]: en qué tele se eligió la calidad; en otra vale la calidad de esa otra. */
    internal data class Entry(val key: String, val tvHash: Int, val choice: StreamChoice)

    private val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, "series-choices-io").apply { isDaemon = true } }
    private var file: File? = null
    private var entries: List<Entry> = emptyList()
    private var touched = false

    fun init(context: Context) = init(File(context.filesDir, FILE))

    internal fun init(target: File) {
        synchronized(this) { file = target }
        ioExecutor.execute {
            val decoded = decode(runCatching { target.takeIf { it.exists() }?.readText().orEmpty() }.getOrDefault(""))
            synchronized(this) { if (!touched) entries = decoded }
        }
    }

    /** Lo recordado para esta serie; la calidad solo si se eligió en la misma tele. null = nada guardado. */
    @Synchronized
    fun choiceFor(video: VideoUrl?, tvLocation: String?, tvQuality: Int?): StreamChoice? {
        val key = video?.let { keyFor(it.title, it.pageUrl) } ?: return null
        val entry = entries.firstOrNull { it.key == key } ?: return null
        return if (tvLocation != null && entry.tvHash == tvLocation.hashCode()) entry.choice
        else entry.choice.copy(maxHeight = tvQuality)
    }

    @Synchronized
    fun remember(video: VideoUrl, tvLocation: String, choice: StreamChoice) {
        val key = keyFor(video.title, video.pageUrl) ?: return
        // Un archivo elegido a mano es de ese capítulo: ni él ni su desfase sirven para el que sigue
        val localFile = choice.subtitleUrl?.let { !it.startsWith("http", ignoreCase = true) } == true
        val kept = choice.copy(
            subtitleUrl = null,
            conversion = Conversion.NONE, // eso es de la TV, no de la serie
            subtitles = if (localFile) null else choice.subtitles,
            subtitleLabel = if (localFile) null else choice.subtitleLabel,
            subtitleOffsetMs = if (localFile) 0L else choice.subtitleOffsetMs
        )
        save(listOf(Entry(key, tvLocation.hashCode(), kept)) + entries.filterNot { it.key == key })
    }

    @Synchronized
    fun clear() = save(emptyList())

    private fun save(updated: List<Entry>) {
        touched = true
        entries = updated.take(MAX_SERIES)
        val target = file ?: return
        val payload = encode(entries)
        ioExecutor.execute { HistoryTsv.writeAtomically(target, payload) }
    }

    internal fun export(): String {
        ioExecutor.submit {}.get()
        return synchronized(this) { encode(entries) }
    }

    /** Suma las de una copia sin pisar lo que ya se eligió en este celular. */
    internal fun merge(text: String) {
        ioExecutor.submit {}.get()
        synchronized(this) { save((entries + decode(text)).distinctBy { it.key }) }
    }

    internal fun flushForTest() {
        ioExecutor.submit {}.get()
    }

    internal fun encode(entries: List<Entry>): String = entries.joinToString("\n") { (key, tv, c) ->
        listOf(
            key, tv.toString(), c.maxHeight?.toString().orEmpty(), c.audioKey.orEmpty(),
            c.subtitles?.toString().orEmpty(), c.subtitleLabel.orEmpty(), c.subtitleOffsetMs.toString()
        ).joinToString("\t") { HistoryTsv.escape(it) }
    }

    internal fun decode(text: String): List<Entry> = text.lines().filter { it.isNotBlank() }.mapNotNull { line ->
        val f = line.split('\t').map { HistoryTsv.unescape(it) }
        if (f.size < 7 || f[0].isBlank()) return@mapNotNull null
        Entry(
            f[0], f[1].toIntOrNull() ?: 0,
            StreamChoice(
                maxHeight = f[2].toIntOrNull()?.takeIf { it > 0 },
                audioKey = f[3].ifEmpty { null },
                subtitles = f[4].toBooleanStrictOrNull(),
                subtitleLabel = f[5].ifEmpty { null },
                subtitleOffsetMs = f[6].toLongOrNull() ?: 0L
            )
        )
    }.take(MAX_SERIES)

    // "S01E02", "1x02", "Temporada 1", "Capítulo 5", "Episode 5", "T1 E5"
    private val EPISODE = Regex(
        """\b(?:s\d{1,2}\s*e\d{1,4}|t\d{1,2}\s*[ex]?\s*\d{1,4}|\d{1,2}x\d{1,4}|""" +
            """(?:temporada|season|capitulos?|cap|episodios?|episodes?|ep|chapter)\s*\d{1,4}|""" +
            """\d{1,2}(?:ra|da|ta|na|a|st|nd|rd|th)?\s+(?:temporada|season))\b"""
    )
    private val FILLER = Regex("""^(?:(?:ver|mirar|watch|online|gratis|de|del|la|el|of|the)\s+)+""")
    private val NUMBERS = Regex("""\d+""")

    /** "ejemplo.com|dark" para «Dark 1x03 — Ejemplo»; null si el título no alcanza para reconocer la serie. */
    internal fun keyFor(title: String?, pageUrl: String?): String? {
        val clean = Normalizer.normalize(title.orEmpty(), Normalizer.Form.NFD)
            .replace(Regex("""\p{M}+"""), "")
            .lowercase(Locale.ROOT)
            .replace(Regex("""[^\p{L}\p{N}]+"""), " ")
            .trim()
        val marker = EPISODE.find(clean)
        val name = if (marker == null) {
            // Sin marca de capítulo: "One Piece 1071" y "One Piece 1072" son la misma serie
            NUMBERS.replace(clean, "#")
        } else {
            val before = strip(clean.substring(0, marker.range.first))
            if (before.length >= MIN_NAME) before
            else strip(EPISODE.replace(clean.substring(marker.range.last + 1), " "))
        }.replace(Regex("""\s+"""), " ").trim()
        if (name.count { it.isLetter() } < MIN_NAME) return null
        val host = runCatching { URI(pageUrl.orEmpty()).host }.getOrNull().orEmpty().lowercase(Locale.ROOT).removePrefix("www.")
        return "$host|$name"
    }

    private fun strip(text: String) = FILLER.replace(text.trim() + " ", "").trim()
}
