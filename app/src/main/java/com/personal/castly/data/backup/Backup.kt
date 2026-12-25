package com.personal.castly.data.backup

import android.content.Context
import com.personal.castly.data.db.FavoriteCategory
import com.personal.castly.data.history.CastHistory
import com.personal.castly.data.history.HistoryTsv
import com.personal.castly.data.history.SeriesChoices
import com.personal.castly.data.iptv.IptvStore
import com.personal.castly.data.repository.FavoritesRepository
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Lo que tiene de malo el archivo elegido, dicho para la persona. Los demás errores son del sistema. */
class BackupException(message: String) : IOException(message)

/**
 * El contenido de una copia de seguridad: un ZIP con archivos de texto, los mismos que usa la app.
 * No lleva sesiones, cookies ni la credencial de OpenSubtitles.
 */
internal data class BackupContent(
    val sites: List<Site> = emptyList(),
    val history: String = "",
    val series: String = "",
    val playlists: List<IptvStore.Saved> = emptyList(),
    val channels: List<String> = emptyList()
) {
    data class Site(val title: String, val url: String, val category: FavoriteCategory)

    fun writeTo(output: OutputStream) {
        ZipOutputStream(output).use { zip ->
            fun entry(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
            entry(MARK, "$VERSION")
            entry(SITES, sites.joinToString("\n") { tsv(it.title, it.url, it.category.name) })
            entry(HISTORY, history)
            entry(SERIES, series)
            entry(CHANNELS, channels.joinToString("\n") { HistoryTsv.escape(it) })
            entry(PLAYLISTS, playlists.joinToString("\n") { tsv(it.name, it.sourceUrl.orEmpty()) })
            playlists.forEachIndexed { i, list -> entry("listas/$i.m3u", list.text) }
        }
    }

    companion object {
        private const val VERSION = 1
        private const val MARK = "castly.txt"
        private const val SITES = "sitios.tsv"
        private const val HISTORY = "historial.tsv"
        private const val SERIES = "series.tsv"
        private const val CHANNELS = "canales_favoritos.txt"
        private const val PLAYLISTS = "listas.tsv"
        private const val MAX_ENTRY_BYTES = IptvStore.MAX_M3U_BYTES
        private const val MAX_ENTRIES = 6 + IptvStore.MAX_PLAYLISTS

        private fun tsv(vararg fields: String) = fields.joinToString("\t") { HistoryTsv.escape(it) }
        private fun rows(text: String?) = text.orEmpty().lines().filter { it.isNotBlank() }
            .map { line -> line.split('\t').map { HistoryTsv.unescape(it) } }

        /** El archivo lo elige la persona y puede ser cualquiera: solo se leen los nombres conocidos y con tope. */
        fun readFrom(input: InputStream): BackupContent {
            val files = HashMap<String, String>()
            try {
                ZipInputStream(input).use { zip ->
                    var count = 0
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        if (entry.isDirectory) continue
                        if (++count > MAX_ENTRIES || !isKnown(entry.name)) throw BackupException(NOT_A_BACKUP)
                        files[entry.name] = readBounded(zip)
                    }
                }
            } catch (_: ZipException) {
                throw BackupException(NOT_A_BACKUP)
            }
            val version = files[MARK]?.trim()?.toIntOrNull() ?: throw BackupException(NOT_A_BACKUP)
            if (version > VERSION) throw BackupException("Esa copia es de una versión más nueva de Castly. Actualizá la app y probá de nuevo.")
            return BackupContent(
                sites = rows(files[SITES]).mapNotNull { f ->
                    val url = f.getOrNull(1)?.takeIf(::isWeb) ?: return@mapNotNull null
                    Site(f[0], url, FavoriteCategory.entries.firstOrNull { it.name == f.getOrNull(2) } ?: FavoriteCategory.OTROS)
                },
                history = files[HISTORY].orEmpty(),
                series = files[SERIES].orEmpty(),
                playlists = rows(files[PLAYLISTS]).mapIndexedNotNull { i, f ->
                    files["listas/$i.m3u"]?.let { IptvStore.Saved(f[0], f.getOrNull(1)?.takeIf(::isWeb), it) }
                },
                channels = rows(files[CHANNELS]).map { it[0] }.filter(::isWeb)
            )
        }

        private fun isKnown(name: String) =
            name in setOf(MARK, SITES, HISTORY, SERIES, CHANNELS, PLAYLISTS) || Regex("""listas/\d{1,2}\.m3u""").matches(name)

        private fun readBounded(input: InputStream): String {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) return out.toString(Charsets.UTF_8.name())
                if (out.size() + read > MAX_ENTRY_BYTES) throw BackupException(NOT_A_BACKUP)
                out.write(buffer, 0, read)
            }
        }

        fun isWeb(url: String) = url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

        const val NOT_A_BACKUP = "Ese archivo no es una copia de Castly."
    }
}

/** Guardar y recuperar sitios, historial, elecciones por serie y listas de canales. Bloqueante: llamar en IO. */
object Backup {

    /** Lo que se agregó al restaurar. */
    data class Restored(val sites: Int, val videos: Int, val playlists: Int, val channels: Int) {
        override fun toString(): String {
            fun part(n: Int, one: String, many: String) = if (n == 0) null else "$n ${if (n == 1) one else many}"
            return listOfNotNull(
                part(sites, "sitio", "sitios"), part(videos, "video del historial", "videos del historial"),
                part(playlists, "lista de canales", "listas de canales"), part(channels, "canal favorito", "canales favoritos")
            ).joinToString(", ").ifEmpty { "no había nada nuevo" }
        }
    }

    suspend fun save(context: Context, output: OutputStream) = BackupContent(
        sites = FavoritesRepository(context).getAll().map { BackupContent.Site(it.title, it.url, it.category) },
        history = CastHistory.export(),
        series = SeriesChoices.export(),
        playlists = IptvStore.export(),
        channels = IptvStore.exportFavorites()
    ).writeTo(output)

    /** Suma lo de la copia a lo que ya hay: nunca borra ni pisa. */
    suspend fun restore(context: Context, input: InputStream): Restored {
        val content = BackupContent.readFrom(input)
        val favorites = FavoritesRepository(context)
        val known = favorites.getAll().map { FavoritesRepository.normalizeUrl(it.url) }.toHashSet()
        val sites = content.sites.filter { known.add(FavoritesRepository.normalizeUrl(it.url)) }
        sites.forEach { favorites.addFavorite(it.title, it.url, it.category) }
        val videos = CastHistory.merge(content.history)
        SeriesChoices.merge(content.series)
        return Restored(sites.size, videos, IptvStore.merge(content.playlists), IptvStore.mergeFavorites(content.channels))
    }
}
