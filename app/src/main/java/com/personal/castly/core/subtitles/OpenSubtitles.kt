package com.personal.castly.core.subtitles

import com.personal.castly.BuildConfig
import com.personal.castly.core.stream.UpstreamClient
import java.io.File
import java.io.IOException
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject

/** Qué se busca: el nombre y, en una serie, la temporada y el capítulo. */
data class SubtitleQuery(val name: String, val season: Int? = null, val episode: Int? = null) {

    /** Como lo escribiría una persona: «dark 1x03». */
    val text: String get() = when {
        season != null && episode != null -> "$name ${season}x${episode.toString().padStart(2, '0')}"
        else -> name
    }

    companion object {
        private val SEASON_EPISODE = listOf(
            Regex("""\bs(\d{1,2})\s*e(\d{1,4})\b"""),
            Regex("""\bt(\d{1,2})\s*[ex]?\s*(\d{1,4})\b"""),
            Regex("""\b(\d{1,2})x(\d{1,4})\b"""),
            Regex("""\b(?:temporada|season)\s*(\d{1,2})\s*(?:capitulo|cap|episodio|episode|ep)\s*(\d{1,4})\b""")
        )
        private val FILLER = Regex("""\b(?:ver|mirar|watch|online|gratis|free|latino|castellano|subtitulad[ao]|sub|vose|hd|full|1080p|720p|pelicula|completa|serie|espanol)\b""")

        /** Del título de una página o de lo que escribió la persona. */
        fun from(title: String): SubtitleQuery {
            // Lo que va después de una barra o un guion largo suele ser el nombre del sitio
            val main = title.split(" | ", " — ", " – ").firstOrNull { it.isNotBlank() }.orEmpty()
            val clean = Normalizer.normalize(main, Normalizer.Form.NFD).replace(Regex("""\p{M}+"""), "")
                .lowercase(Locale.ROOT).replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()
            val marker = SEASON_EPISODE.firstNotNullOfOrNull { it.find(clean) }
            val name = clean.substring(0, marker?.range?.first ?: clean.length).ifBlank { clean.substring((marker?.range?.last ?: -1) + 1) }
            val short = FILLER.replace(name, " ").replace(Regex("""\s+"""), " ").trim().ifEmpty { name.trim() }
            return SubtitleQuery(short, marker?.groupValues?.get(1)?.toIntOrNull(), marker?.groupValues?.get(2)?.toIntOrNull())
        }
    }
}

data class FoundSubtitle(
    val fileId: Long,
    /** El nombre de la versión del video para la que se hizo. */
    val release: String,
    /** Película, o serie y capítulo. */
    val title: String,
    val language: String,
    val downloads: Int,
    val automatic: Boolean
)

/**
 * Cliente de la API de OpenSubtitles.com. La clave es de la aplicación (así lo piden sus términos):
 * alcanza para 5 descargas por día sin cuenta; para más, cada persona entra con la suya.
 */
class OpenSubtitles(
    private val apiKey: String = BuildConfig.OPENSUBTITLES_KEY,
    private val baseUrl: String = "https://api.opensubtitles.com/api/v1/",
    private val userToken: () -> String? = { null }
) {
    /** El cupo del día se terminó. [canSignIn]: con una cuenta propia hay más. */
    class QuotaException(message: String, val canSignIn: Boolean) : IOException(message)

    private val client: OkHttpClient by lazy {
        UpstreamClient.sharedOkHttpClient().newBuilder().callTimeout(20, TimeUnit.SECONDS).build()
    }

    private fun request(url: okhttp3.HttpUrl, token: String? = null) = Request.Builder().url(url)
        .header("Api-Key", apiKey)
        .header("User-Agent", "Castly v${BuildConfig.VERSION_NAME}")
        .header("Accept", "*/*")
        .apply { if (token != null) header("Authorization", "Bearer $token") }

    /** Bloqueante. [languages]: códigos del servicio ("es", "en"), en minúscula. */
    fun search(query: SubtitleQuery, languages: List<String>): List<FoundSubtitle> {
        if (query.name.isBlank()) return emptyList()
        // Ordenados y en minúscula, como piden, para que no conteste con una redirección
        val params = sortedMapOf("languages" to languages.sorted().joinToString(","), "query" to query.name.lowercase(Locale.ROOT))
        query.season?.let { params["season_number"] = it.toString() }
        query.episode?.let { params["episode_number"] = it.toString() }
        val url = (baseUrl + "subtitles").toHttpUrl().newBuilder().apply { params.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
        val data = send(request(url).get().build()).optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).mapNotNull { i ->
            val a = data.optJSONObject(i)?.optJSONObject("attributes") ?: return@mapNotNull null
            val files = a.optJSONArray("files") ?: return@mapNotNull null
            // Las partidas en varios discos no sirven para un video entero
            val file = files.optJSONObject(0)?.takeIf { files.length() == 1 } ?: return@mapNotNull null
            val id = file.optLong("file_id").takeIf { it > 0 } ?: return@mapNotNull null
            val feature = a.optJSONObject("feature_details")
            val episode = feature?.optInt("episode_number") ?: 0
            val name = feature?.text("parent_title") ?: feature?.text("title") ?: feature?.text("movie_name") ?: query.name
            FoundSubtitle(
                fileId = id,
                release = a.text("release") ?: file.text("file_name") ?: "Sin nombre",
                title = if (episode > 0) "$name ${feature!!.optInt("season_number")}x${episode.toString().padStart(2, '0')}"
                else name + (feature?.optInt("year")?.takeIf { it > 0 }?.let { " ($it)" }.orEmpty()),
                language = a.text("language").orEmpty(),
                downloads = a.optInt("download_count"),
                automatic = a.optBoolean("ai_translated") || a.optBoolean("machine_translated")
            )
        }.distinctBy { it.fileId }.sortedWith(compareBy<FoundSubtitle> { it.automatic }.thenByDescending { it.downloads })
    }

    /** Bloqueante. El contenido del .srt. Cuenta para el cupo del día. */
    fun download(fileId: Long): ByteArray {
        val token = userToken()
        val body = JSONObject().put("file_id", fileId).put("sub_format", "srt").toString().toRequestBody(JSON)
        val answer = send(request((baseUrl + "download").toHttpUrl(), token).post(body).build(), signedIn = token != null)
        val link = answer.text("link") ?: throw IOException("OpenSubtitles no dio el archivo")
        client.newCall(Request.Builder().url(link).header("User-Agent", "Castly v${BuildConfig.VERSION_NAME}").build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("no se pudo bajar el subtítulo (HTTP ${resp.code})")
            val source = resp.body?.source() ?: throw IOException("el subtítulo vino vacío")
            if (source.request(MAX_BYTES + 1)) throw IOException("el archivo es demasiado grande para ser un subtítulo")
            return source.readByteArray()
        }
    }

    /** Bloqueante. Entra con la cuenta de la persona y devuelve la credencial; la contraseña no se guarda. */
    fun signIn(user: String, password: String): String {
        val body = JSONObject().put("username", user).put("password", password).toString().toRequestBody(JSON)
        return send(request((baseUrl + "login").toHttpUrl()).post(body).build(), signingIn = true).text("token")
            ?: throw IOException("OpenSubtitles no aceptó la cuenta")
    }

    private fun send(request: Request, signedIn: Boolean = false, signingIn: Boolean = false): JSONObject =
        client.newCall(request).execute().use { resp ->
            val json = try {
                JSONObject(resp.body?.string().orEmpty())
            } catch (_: JSONException) {
                null
            }
            when {
                resp.isSuccessful -> json ?: throw IOException("OpenSubtitles contestó algo que no se entiende")
                resp.code == 401 && signingIn -> throw IOException("Usuario o contraseña incorrectos")
                resp.code == 401 -> throw QuotaException("La sesión de OpenSubtitles venció: volvé a entrar.", canSignIn = true)
                resp.code == 406 && json?.has("remaining") == true -> throw QuotaException(
                    if (signedIn) "Se terminaron las descargas de tu cuenta por hoy." else "Se terminaron las descargas de hoy sin cuenta.",
                    canSignIn = !signedIn
                )
                resp.code == 406 && json?.text("message")?.contains("token", ignoreCase = true) == true ->
                    throw QuotaException("La sesión de OpenSubtitles venció: volvé a entrar.", canSignIn = true)
                resp.code == 429 -> throw IOException("Demasiados pedidos juntos: esperá unos segundos y probá de nuevo.")
                resp.code == 403 -> throw IOException("La búsqueda no está disponible en esta versión de Castly. Podés cargar un archivo con «+ Archivo».")
                else -> throw IOException("OpenSubtitles contestó con un error (HTTP ${resp.code}).")
            }
        }

    companion object {
        private val JSON = "application/json".toMediaType()
        private const val MAX_BYTES = 4L * 1024 * 1024
        private const val MAX_KEPT = 40

        /** Sin la clave de la aplicación (una compilación propia) el buscador no aparece. */
        val available: Boolean get() = BuildConfig.OPENSUBTITLES_KEY.isNotBlank()

        /** Guarda lo bajado en el celular: volver a usarlo no gasta otra descarga. */
        fun store(folder: File, fileId: Long, content: ByteArray): File {
            folder.mkdirs()
            val file = File(folder, "$fileId.srt")
            file.writeBytes(content)
            folder.listFiles().orEmpty().sortedByDescending { it.lastModified() }.drop(MAX_KEPT).forEach { it.delete() }
            return file
        }

        private fun JSONObject.text(name: String): String? =
            if (isNull(name)) null else optString(name).trim().takeIf { it.isNotEmpty() }
    }
}
