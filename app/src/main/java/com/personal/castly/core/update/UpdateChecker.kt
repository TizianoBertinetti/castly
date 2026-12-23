package com.personal.castly.core.update

import com.personal.castly.BuildConfig
import com.personal.castly.data.settings.AppSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Aviso de versión nueva: pregunta a GitHub cuál es la última release publicada (los borradores y
 * las prereleases no cuentan). El pedido no lleva datos del usuario, ni siquiera la versión instalada.
 * Sin red, sin releases o con una respuesta rara no pasa nada.
 */
object UpdateChecker {
    private const val LATEST_URL = "https://api.github.com/repos/TizianoBertinetti/castly/releases/latest"
    private const val RELEASES_URL = "https://github.com/TizianoBertinetti/castly/releases"
    private const val MAX_BODY_BYTES = 512L * 1024
    const val INTERVAL_MS = 24L * 60 * 60 * 1000

    /** Respuesta de GitHub; [tag] null = no hay releases (404) o la respuesta no sirve. */
    data class Answer(val tag: String?)

    private val _newVersion = MutableStateFlow<String?>(null)
    /** Tag de una versión más nueva que la instalada, o null. */
    val newVersion: StateFlow<String?> = _newVersion.asStateFlow()

    private val client by lazy {
        OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()
    }

    /** Bloqueante: llamar desde Dispatchers.IO. */
    fun check(
        now: Long = System.currentTimeMillis(),
        current: String = BuildConfig.VERSION_NAME,
        fetch: () -> Answer? = { fetchLatest(client, LATEST_URL) }
    ) {
        if (!AppSettings.checkUpdates.value) {
            _newVersion.value = null
            return
        }
        var tag = AppSettings.latestReleaseTag()
        if (isDue(now, AppSettings.lastUpdateCheck())) {
            val answer = fetch()
            // El intento cuenta aunque falle: si no, sin red o con el límite de GitHub se preguntaría en cada arranque
            if (answer != null) tag = answer.tag
            AppSettings.saveUpdateCheck(now, tag)
        }
        // Se vuelve a mirar el ajuste: pudieron apagarlo mientras se esperaba la respuesta
        _newVersion.value = tag?.takeIf { AppSettings.checkUpdates.value && isNewer(it, current) }
    }

    /** Una vez por día; un reloj atrasado respecto de la última consulta también vuelve a preguntar. */
    fun isDue(now: Long, last: Long): Boolean = last <= 0L || now < last || now - last >= INTERVAL_MS

    /** null = no se pudo preguntar (sin red, límite de GitHub): se conserva lo último que se supo. */
    fun fetchLatest(client: OkHttpClient, url: String): Answer? = runCatching {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Castly")
            .header("Accept", "application/vnd.github+json")
            .build()
        client.newCall(request).execute().use { response ->
            when {
                response.isSuccessful -> Answer(tagOf(response.peekBody(MAX_BODY_BYTES).string()))
                response.code == 404 -> Answer(null)
                else -> null
            }
        }
    }.getOrNull()

    fun tagOf(json: String): String? =
        Regex("\"tag_name\"\\s*:\\s*\"([^\"\\\\]+)\"").find(json)?.groupValues?.get(1)
            ?.takeIf { parseVersion(it) != null }

    /** "v1.2.3" -> [1, 2, 3]; el sufijo ("-beta", "-debug") no cuenta. */
    fun parseVersion(raw: String): List<Int>? {
        val match = Regex("v?(\\d{1,6}(?:\\.\\d{1,6}){0,3})(?:[-+][0-9A-Za-z.-]+)?").matchEntire(raw.trim())
        return match?.groupValues?.get(1)?.split('.')?.map { it.toInt() }
    }

    fun isNewer(candidate: String, current: String): Boolean {
        val a = parseVersion(candidate) ?: return false
        val b = parseVersion(current) ?: return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val diff = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
            if (diff != 0) return diff > 0
        }
        // Mismo número: la estable le gana a su beta (1.0.0 es más nueva que 1.0.0-beta.1)
        return isPrerelease(current) && !isPrerelease(candidate)
    }

    /** "-debug" es la compilación de desarrollo, no una versión previa. */
    private fun isPrerelease(raw: String): Boolean =
        raw.trim().substringBefore('+').substringAfter('-', "").let { it.isNotEmpty() && it != "debug" }

    /** Página de descarga de [tag] (ya validado por [tagOf]). */
    fun releaseUrl(tag: String): String = "$RELEASES_URL/tag/$tag"
}
