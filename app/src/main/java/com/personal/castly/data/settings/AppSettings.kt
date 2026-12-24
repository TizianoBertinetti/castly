package com.personal.castly.data.settings

import com.personal.castly.BuildConfig
import com.personal.castly.core.stream.WebAspectFit
import com.personal.castly.core.stream.WebReceiverDisplayPrefs
import com.personal.castly.core.stream.WebSubtitleBackground
import com.personal.castly.core.stream.WebSubtitleColor
import com.personal.castly.core.stream.WebSubtitleSize
import com.personal.castly.core.stream.convert.Conversion
import com.personal.castly.core.stream.convert.ConvertMode
import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.URI
import java.util.Locale

/** Buscador del navegador: define la página de inicio y adónde van las búsquedas de la barra. */
enum class SearchEngine(val displayName: String, val homeUrl: String, private val queryUrl: String) {
    GOOGLE("Google", "https://www.google.com", "https://www.google.com/search?q="),
    DUCKDUCKGO("DuckDuckGo", "https://duckduckgo.com", "https://duckduckgo.com/?q="),
    BING("Bing", "https://www.bing.com", "https://www.bing.com/search?q=");

    fun searchUrl(query: String): String = queryUrl + java.net.URLEncoder.encode(query, Charsets.UTF_8.name())
}

/** Tema visual de la app. [COLON] es el rojinegro de las primeras versiones: queda en el código pero no se ofrece. */
enum class AppTheme {
    COLON,
    LIGHT,
    DARK,
    SYSTEM;

    val displayName: String get() = when (this) {
        DARK -> "Oscuro"
        SYSTEM -> "Sistema"
        else -> "Claro"
    }

    companion object {
        val DEFAULT: AppTheme get() = LIGHT

        /** Los que se pueden elegir: el de Colón (nombre y colores de un club) no. */
        val choices: List<AppTheme> get() = entries - COLON

        /** Valor guardado -> tema; cualquier cosa desconocida cae en [DEFAULT]. */
        fun fromStored(name: String?): AppTheme = choices.firstOrNull { it.name == name } ?: DEFAULT
    }
}

/** Escala global de la interfaz (texto, botones, íconos y espaciado). */
enum class UiScale(val displayName: String, val scaleFactor: Float) {
    SMALL("Pequeño", 0.86f),
    MEDIUM("Mediano", 1.0f),
    LARGE("Grande", 1.14f);

    companion object {
        val DEFAULT: UiScale = MEDIUM

        /** Valor guardado -> escala; cualquier valor desconocido cae en [DEFAULT]. */
        fun fromStored(name: String?): UiScale = entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}

/** Qué se sabe de un sitio sobre pasar solo al próximo capítulo. */
enum class EpisodeSupport {
    /** La página enlaza al próximo capítulo, pero todavía no se pasó solo ninguna vez. */
    FOUND,
    /** Ya pasó solo al próximo capítulo en este celular. */
    WORKS,
    /** Se intentó y el video no apareció solo (pide tocar varias cosas, verificación, etc.). */
    FAILED
}

/**
 * Ajustes de la app (SharedPreferences). Se inicializa en CastlyApp; cada ajuste se expone
 * como StateFlow para que la UI y el navegador reaccionen al cambio sin reiniciar.
 */
object AppSettings {

    private const val PREFS = "castly_settings"
    private const val KEY_OPEN_BROWSER = "open_browser_on_start"
    private const val KEY_SEARCH_ENGINE = "search_engine"
    private const val KEY_ADBLOCK = "adblock_enabled"
    private const val KEY_ADBLOCK_PAUSED_SITES = "adblock_paused_sites"
    private const val KEY_DIAGNOSTICS = "diagnostics_mode"
    private const val KEY_APP_THEME = "app_theme"
    private const val KEY_UI_SCALE = "ui_scale"
    private const val KEY_KNOWN_TVS = "known_tv_locations"
    private const val KEY_SUBTITLES = "send_subtitles"
    private const val KEY_LOW_LATENCY_LIVE = "low_latency_live"
    private const val KEY_LAST_TV_DIRECT = "cast_to_last_tv"
    private const val KEY_QUALITY_PREFIX = "quality_for_"
    private const val KEY_CONVERT_PREFIX = "convert_for_"
    private const val KEY_BURN_PREFIX = "burn_for_"
    private const val KEY_AUDIO = "audio_key"
    private const val KEY_PHONE_AUDIO_OFFSET = "phone_audio_offset_ms"
    private const val KEY_SUBTITLE_ACCOUNT = "subtitle_account_token"
    private const val KEY_ONBOARDING_COMPLETED = "onboarding_completed"
    private const val KEY_WEB_ASPECT_FIT = "web_aspect_fit"
    private const val KEY_WEB_SUB_SIZE = "web_sub_size"
    private const val KEY_WEB_SUB_COLOR = "web_sub_color"
    private const val KEY_WEB_SUB_BG = "web_sub_bg"
    private const val KEY_AUTO_NEXT_EPISODE = "auto_next_episode"
    private const val KEY_VOLUME_KEYS_TV = "volume_keys_control_tv"
    private const val KEY_EPISODE_SITES = "episode_sites"
    private const val KEY_CHECK_UPDATES = "check_updates"
    private const val KEY_LAST_UPDATE_CHECK = "last_update_check"
    private const val KEY_LATEST_RELEASE = "latest_release_tag"
    private const val MAX_KNOWN_TVS = 5
    private const val MAX_EPISODE_SITES = 100

    private lateinit var prefs: SharedPreferences

    private val _openBrowserOnStart = MutableStateFlow(false)
    val openBrowserOnStart: StateFlow<Boolean> = _openBrowserOnStart.asStateFlow()

    private val _searchEngine = MutableStateFlow(SearchEngine.GOOGLE)
    val searchEngine: StateFlow<SearchEngine> = _searchEngine.asStateFlow()

    private val _adBlockEnabled = MutableStateFlow(true)
    val adBlockEnabled: StateFlow<Boolean> = _adBlockEnabled.asStateFlow()

    private val _adBlockPausedSites = MutableStateFlow<Set<String>>(emptySet())
    /** Dominios en los que el usuario pausó el bloqueador de anuncios. */
    val adBlockPausedSites: StateFlow<Set<String>> = _adBlockPausedSites.asStateFlow()

    private val _diagnosticsMode = MutableStateFlow(false)
    /** Muestra en el navegador el registro de pedidos de la página (para sitios que no levantan el video). */
    val diagnosticsMode: StateFlow<Boolean> = _diagnosticsMode.asStateFlow()


    private val _appTheme = MutableStateFlow(AppTheme.DEFAULT)
    /** Tema visual elegido; la UI lo observa y cambia al instante. */
    val appTheme: StateFlow<AppTheme> = _appTheme.asStateFlow()

    private val _uiScale = MutableStateFlow(UiScale.DEFAULT)
    /** Escala visual elegida (Pequeño / Mediano / Grande); la UI reacciona al instante. */
    val uiScale: StateFlow<UiScale> = _uiScale.asStateFlow()

    private val _subtitlesEnabled = MutableStateFlow(true)
    /** Mandar al TV los subtítulos en español cuando el video no está en español. */
    val subtitlesEnabled: StateFlow<Boolean> = _subtitlesEnabled.asStateFlow()

    private val _lowLatencyLive = MutableStateFlow(false)
    /** Reduce al mínimo el atraso en vivos (borde más nuevo, poll rápido y salto de atrasos). */
    val lowLatencyLive: StateFlow<Boolean> = _lowLatencyLive.asStateFlow()

    private val _castToLastTv = MutableStateFlow(true)
    /** El botón de enviar manda directo a la última TV usada si está prendida (sin elegir de la lista). */
    val castToLastTv: StateFlow<Boolean> = _castToLastTv.asStateFlow()

    private val _autoNextEpisode = MutableStateFlow(true)
    /** Al terminar un capítulo, abrir y mandar el siguiente de la serie. */
    val autoNextEpisode: StateFlow<Boolean> = _autoNextEpisode.asStateFlow()

    private val _volumeKeysControlTv = MutableStateFlow(true)
    /** Los botones de volumen del celular manejan el del TV mientras se envía; si no, el del celular. */
    val volumeKeysControlTv: StateFlow<Boolean> = _volumeKeysControlTv.asStateFlow()

    private val _episodeSites = MutableStateFlow<Map<String, EpisodeSupport>>(emptyMap())
    /** Sitios ya visitados (dominio) donde se encontró el próximo capítulo, y si de verdad pasó solo. */
    val episodeSites: StateFlow<Map<String, EpisodeSupport>> = _episodeSites.asStateFlow()

    private val _onboardingCompleted = MutableStateFlow(false)
    /** Si el usuario ya completó o salteó el onboarding de primer uso. */
    val onboardingCompleted: StateFlow<Boolean> = _onboardingCompleted.asStateFlow()

    private val _checkUpdates = MutableStateFlow(true)
    /** Consultar en GitHub si hay una versión nueva. */
    val checkUpdates: StateFlow<Boolean> = _checkUpdates.asStateFlow()

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _openBrowserOnStart.value = prefs.getBoolean(KEY_OPEN_BROWSER, false)
        _searchEngine.value = prefs.getString(KEY_SEARCH_ENGINE, null)
            ?.let { name -> SearchEngine.entries.firstOrNull { it.name == name } }
            ?: SearchEngine.GOOGLE
        _adBlockEnabled.value = prefs.getBoolean(KEY_ADBLOCK, true)
        _adBlockPausedSites.value = prefs.getString(KEY_ADBLOCK_PAUSED_SITES, null)
            ?.lines()?.mapNotNull(::normalizeSiteHost)?.toSortedSet().orEmpty()
        _diagnosticsMode.value = prefs.getBoolean(KEY_DIAGNOSTICS, false)
        _appTheme.value = AppTheme.fromStored(prefs.getString(KEY_APP_THEME, null))
        _uiScale.value = UiScale.fromStored(prefs.getString(KEY_UI_SCALE, null))
        _subtitlesEnabled.value = prefs.getBoolean(KEY_SUBTITLES, true)
        _lowLatencyLive.value = prefs.getBoolean(KEY_LOW_LATENCY_LIVE, false)
        _castToLastTv.value = prefs.getBoolean(KEY_LAST_TV_DIRECT, true)
        _autoNextEpisode.value = prefs.getBoolean(KEY_AUTO_NEXT_EPISODE, true)
        _volumeKeysControlTv.value = prefs.getBoolean(KEY_VOLUME_KEYS_TV, true)
        _episodeSites.value = prefs.getString(KEY_EPISODE_SITES, null)?.lines()?.mapNotNull { line ->
            val support = EpisodeSupport.entries.firstOrNull { it.name == line.substringAfter(' ', "") }
            support?.let { line.substringBefore(' ') to it }
        }?.toMap().orEmpty()
        _onboardingCompleted.value = prefs.getBoolean(KEY_ONBOARDING_COMPLETED, false)
        _checkUpdates.value = prefs.getBoolean(KEY_CHECK_UPDATES, true)
    }

    fun setCheckUpdates(value: Boolean) {
        _checkUpdates.value = value
        if (::prefs.isInitialized) prefs.edit { putBoolean(KEY_CHECK_UPDATES, value) }
    }

    /** Cuándo respondió GitHub por última vez (0 = nunca) y qué release dijo que era la última. */
    fun lastUpdateCheck(): Long = if (::prefs.isInitialized) prefs.getLong(KEY_LAST_UPDATE_CHECK, 0L) else 0L

    fun latestReleaseTag(): String? = if (::prefs.isInitialized) prefs.getString(KEY_LATEST_RELEASE, null) else null

    fun saveUpdateCheck(atMs: Long, tag: String?) {
        if (!::prefs.isInitialized) return
        prefs.edit {
            putLong(KEY_LAST_UPDATE_CHECK, atMs)
            putString(KEY_LATEST_RELEASE, tag)
        }
    }

    fun setAutoNextEpisode(value: Boolean) {
        _autoNextEpisode.value = value
        if (::prefs.isInitialized) prefs.edit { putBoolean(KEY_AUTO_NEXT_EPISODE, value) }
    }

    fun setVolumeKeysControlTv(value: Boolean) {
        _volumeKeysControlTv.value = value
        if (::prefs.isInitialized) prefs.edit { putBoolean(KEY_VOLUME_KEYS_TV, value) }
    }

    /** Anota lo que se aprendió de un sitio. Haber encontrado el link no pisa el resultado de probarlo. */
    fun setEpisodeSite(url: String, support: EpisodeSupport) {
        val host = normalizeSiteHost(url) ?: return
        synchronized(this) {
            val current = _episodeSites.value
            if (current[host] == support || (support == EpisodeSupport.FOUND && host in current)) return
            saveEpisodeSites((current - host) + (host to support))
        }
    }

    fun clearEpisodeSites() = synchronized(this) { saveEpisodeSites(emptyMap()) }

    private fun saveEpisodeSites(sites: Map<String, EpisodeSupport>) {
        val kept = sites.entries.toList().takeLast(MAX_EPISODE_SITES).associate { it.key to it.value }
        _episodeSites.value = kept
        if (::prefs.isInitialized) {
            prefs.edit { putString(KEY_EPISODE_SITES, kept.entries.joinToString("\n") { "${it.key} ${it.value.name}" }) }
        }
    }

    fun setLowLatencyLive(value: Boolean) {
        _lowLatencyLive.value = value
        if (::prefs.isInitialized) prefs.edit { putBoolean(KEY_LOW_LATENCY_LIVE, value) }
    }

    fun setSubtitlesEnabled(value: Boolean) {
        _subtitlesEnabled.value = value
        prefs.edit { putBoolean(KEY_SUBTITLES, value) }
    }

    /**
     * Calidad máxima elegida para cada TV (el 43" con Wi-Fi flojo puede quedar en 720p y el de 55"
     * en automático). null = automático.
     */
    fun qualityFor(tvLocation: String?): Int? =
        tvLocation?.let { prefs.getInt(KEY_QUALITY_PREFIX + it.hashCode(), 0) }?.takeIf { it > 0 }

    fun setQualityFor(tvLocation: String, maxHeight: Int?) {
        prefs.edit { putInt(KEY_QUALITY_PREFIX + tvLocation.hashCode(), maxHeight ?: 0) }
    }

    /** Credencial de la cuenta de OpenSubtitles (nunca la contraseña). */
    fun subtitleAccountToken(): String? = prefs.getString(KEY_SUBTITLE_ACCOUNT, null)

    fun setSubtitleAccountToken(token: String?) = prefs.edit { putString(KEY_SUBTITLE_ACCOUNT, token) }

    /** Qué convierte el celular para esa TV (de fábrica, nada). */
    fun conversionFor(tvLocation: String?): Conversion = tvLocation?.let {
        Conversion(
            ConvertMode.fromStored(prefs.getString(KEY_CONVERT_PREFIX + it.hashCode(), null)),
            prefs.getBoolean(KEY_BURN_PREFIX + it.hashCode(), false)
        )
    } ?: Conversion.NONE

    fun setConversionFor(tvLocation: String, conversion: Conversion) {
        prefs.edit {
            putString(KEY_CONVERT_PREFIX + tvLocation.hashCode(), conversion.mode.name)
            putBoolean(KEY_BURN_PREFIX + tvLocation.hashCode(), conversion.burnSubtitles)
        }
    }

    /** Idioma de audio elegido la última vez (vale para todos los videos); null = automático. */
    fun audioKey(): String? = prefs.getString(KEY_AUDIO, null)

    fun setAudioKey(key: String?) {
        prefs.edit { putString(KEY_AUDIO, key) }
    }

    /** Preferencias visuales guardadas para el receptor web (ajuste, tamaño/color/fondo de subtítulos). */
    fun webDisplayPrefs(): WebReceiverDisplayPrefs {
        if (!::prefs.isInitialized) return WebReceiverDisplayPrefs()
        return WebReceiverDisplayPrefs(
            playbackRate = 1.0f,
            aspectFit = WebAspectFit.fromWire(prefs.getString(KEY_WEB_ASPECT_FIT, null)),
            subtitleSize = WebSubtitleSize.fromWire(prefs.getString(KEY_WEB_SUB_SIZE, null)),
            subtitleColor = WebSubtitleColor.fromWire(prefs.getString(KEY_WEB_SUB_COLOR, null)),
            subtitleBackground = WebSubtitleBackground.fromWire(prefs.getString(KEY_WEB_SUB_BG, null))
        )
    }

    fun setWebDisplayPrefs(
        aspectFit: WebAspectFit,
        subtitleSize: WebSubtitleSize,
        subtitleColor: WebSubtitleColor,
        subtitleBackground: WebSubtitleBackground
    ) {
        if (!::prefs.isInitialized) return
        prefs.edit {
            putString(KEY_WEB_ASPECT_FIT, aspectFit.wireValue)
            putString(KEY_WEB_SUB_SIZE, subtitleSize.wireValue)
            putString(KEY_WEB_SUB_COLOR, subtitleColor.wireValue)
            putString(KEY_WEB_SUB_BG, subtitleBackground.wireValue)
        }
    }

    fun setCastToLastTv(value: Boolean) {
        _castToLastTv.value = value
        prefs.edit { putBoolean(KEY_LAST_TV_DIRECT, value) }
    }

    fun setAppTheme(value: AppTheme) {
        _appTheme.value = value
        prefs.edit { putString(KEY_APP_THEME, value.name) }
    }

    fun setUiScale(value: UiScale) {
        _uiScale.value = value
        if (::prefs.isInitialized) {
            prefs.edit { putString(KEY_UI_SCALE, value.name) }
        }
    }

    fun setOnboardingCompleted(value: Boolean = true) {
        _onboardingCompleted.value = value
        if (::prefs.isInitialized) {
            prefs.edit { putBoolean(KEY_ONBOARDING_COMPLETED, value) }
        }
    }

    fun setOpenBrowserOnStart(value: Boolean) {
        _openBrowserOnStart.value = value
        prefs.edit { putBoolean(KEY_OPEN_BROWSER, value) }
    }

    fun setSearchEngine(value: SearchEngine) {
        _searchEngine.value = value
        prefs.edit { putString(KEY_SEARCH_ENGINE, value.name) }
    }

    fun setAdBlockEnabled(value: Boolean) {
        _adBlockEnabled.value = value
        prefs.edit { putBoolean(KEY_ADBLOCK, value) }
    }

    /** Extrae y normaliza el dominio de una URL o host (minúsculas, sin `www.`/`m.` ni puerto). */
    fun normalizeSiteHost(urlOrHost: String?): String? {
        val raw = urlOrHost?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val withScheme = if ("://" in raw) raw else "https://$raw"
        val parsedHost = runCatching { URI(withScheme).host }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: raw.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
                .substringAfterLast('@').substringBefore(':')
        val clean = parsedHost.lowercase(Locale.ROOT)
            .trim('[', ']', '.')
            .removePrefix("www.")
            .removePrefix("m.")
        return clean.takeIf { it.isNotEmpty() && '.' in it && !it.any(Char::isWhitespace) }
    }

    /** true si el dominio o alguno de sus dominios padre está en la lista de pausa por sitio. */
    fun isSiteAdBlockPaused(urlOrHost: String?, paused: Set<String> = _adBlockPausedSites.value): Boolean {
        if (paused.isEmpty()) return false
        val host = normalizeSiteHost(urlOrHost) ?: return false
        return paused.any { host == it || host.endsWith(".$it") }
    }

    /** Alterna la pausa del bloqueador para [urlOrHost]; devuelve true si quedó pausado. */
    fun toggleAdBlockPausedSite(urlOrHost: String?): Boolean {
        val host = normalizeSiteHost(urlOrHost) ?: return false
        val current = _adBlockPausedSites.value
        val nowPaused = !isSiteAdBlockPaused(host, current)
        val updated = if (nowPaused) {
            current + host
        } else {
            current.filterNot { host == it || host.endsWith(".$it") }.toSet()
        }
        savePausedSites(updated)
        return nowPaused
    }

    fun removeAdBlockPausedSite(host: String) {
        val normalized = normalizeSiteHost(host) ?: host.lowercase(Locale.ROOT)
        savePausedSites(_adBlockPausedSites.value - normalized)
    }

    fun clearAdBlockPausedSites() {
        savePausedSites(emptySet())
    }

    private fun savePausedSites(sites: Set<String>) {
        val normalized = sites.mapNotNull(::normalizeSiteHost).toSortedSet()
        _adBlockPausedSites.value = normalized
        if (::prefs.isInitialized) {
            prefs.edit { putString(KEY_ADBLOCK_PAUSED_SITES, normalized.joinToString("\n")) }
        }
    }


    fun setDiagnosticsMode(value: Boolean) {
        _diagnosticsMode.value = value
        prefs.edit { putBoolean(KEY_DIAGNOSTICS, value) }
    }

    /** Descripciones UPnP de los últimos TVs usados (el más reciente primero), para encontrarlos sin multicast. */
    fun knownTvLocations(): List<String> =
        prefs.getString(KEY_KNOWN_TVS, null)?.lines()?.filter { it.isNotBlank() }.orEmpty()

    fun rememberTv(location: String) {
        val updated = (listOf(location) + knownTvLocations().filter { it != location }).take(MAX_KNOWN_TVS)
        prefs.edit { putString(KEY_KNOWN_TVS, updated.joinToString("\n")) }
    }

    /** Desfase guardado (en ms) para sincronizar el audio del celular/Bluetooth con el TV. */
    fun phoneAudioOffsetMs(): Long =
        if (::prefs.isInitialized) prefs.getLong(KEY_PHONE_AUDIO_OFFSET, 0L) else 0L

    fun setPhoneAudioOffsetMs(offsetMs: Long) {
        if (::prefs.isInitialized) prefs.edit { putLong(KEY_PHONE_AUDIO_OFFSET, offsetMs) }
    }

    /**
     * Convierte lo que el usuario escribió en la barra en una URL: si parece una dirección la abre,
     * si no, la busca con el buscador elegido.
     */
    fun resolveInput(input: String): String? {
        val query = input.trim()
        if (query.isEmpty()) return null
        return when {
            query.startsWith("http://", ignoreCase = true) || query.startsWith("https://", ignoreCase = true) -> query
            query.contains('.') && !query.contains(' ') -> "https://$query"
            else -> _searchEngine.value.searchUrl(query)
        }
    }
}
