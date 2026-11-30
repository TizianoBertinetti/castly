package com.personal.castly.ui.browser

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.personal.castly.cast.CastManager
import com.personal.castly.core.resolver.PageVideoResolver
import com.personal.castly.core.sniffer.PageState
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.SubtitleTrack
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.StreamChoice
import com.personal.castly.data.history.CastQueue
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.data.db.FavoriteCategory
import com.personal.castly.data.repository.FavoritesRepository
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map

/**
 * ViewModel del Browser. Centraliza todo el estado reactivo:
 * - Estado visual de la página (URL, loading, canGoBack)
 * - Video detectado (dispara el FAB)
 * - Eventos de casting
 */
class BrowserViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = FavoritesRepository(application)

    private val _uiState = MutableStateFlow(BrowserUiState())
    val uiState: StateFlow<BrowserUiState> = _uiState.asStateFlow()

    private val _detectedVideo = MutableStateFlow<VideoUrl?>(null)
    val detectedVideo: StateFlow<VideoUrl?> = _detectedVideo.asStateFlow()

    // Con buffer: un evento no espera a que se cierre el snackbar anterior (C-2)
    private val _events = MutableSharedFlow<BrowserEvent>(extraBufferCapacity = 8)
    val events = _events.asSharedFlow()

    private val _isCurrentUrlFavorite = MutableStateFlow(false)
    val isCurrentUrlFavorite: StateFlow<Boolean> = _isCurrentUrlFavorite.asStateFlow()

    /** Momento en que se detectó el video actual, para agrupar master + variantes del mismo HLS. */
    private var detectedAtMs = 0L

    /** Página de YouTube/VK de la que sale el video detectado, y la resolución en curso. */
    private var resolvedPage: String? = null
    private var resolveJob: Job? = null

    private val _checkingTv = MutableStateFlow(false)
    /** Buscando la última TV después de tocar «Enviar al TV». */
    val checkingTv: StateFlow<Boolean> = _checkingTv.asStateFlow()

    private val _resolving = MutableStateFlow(false)
    /** Se está sacando el video de una página de YouTube/VK/Dailymotion/Vimeo. */
    val resolving: StateFlow<Boolean> = _resolving.asStateFlow()

    /** Subtítulos que cargó el player de la página actual (se mandan con el video). */
    private val pageSubtitles = LinkedHashMap<String, SubtitleTrack>()

    /**
     * YouTube y VK no muestran el video en la red: al abrir la página de un video se pide el
     * stream real. En un SPA (YouTube) cambiar de video no recarga la página, solo la URL.
     */
    private fun resolvePageVideo(pageUrl: String) {
        if (pageUrl == resolvedPage) return
        val previous = resolvedPage
        if (previous != null) {
            resolvedPage = null
            resolveJob?.cancel()
            // El video resuelto era de la página anterior
            if (_detectedVideo.value?.pageUrl == previous) clearDetectedVideo()
        }
        if (PageVideoResolver.siteOf(pageUrl) == null) return
        resolvedPage = pageUrl
        resolveJob = viewModelScope.launch {
            _resolving.value = true
            val resolution = try {
                PageVideoResolver.resolve(pageUrl)
            } finally {
                if (resolvedPage == pageUrl) _resolving.value = false
            }
            if (resolvedPage != pageUrl) return@launch
            when (resolution) {
                is PageVideoResolver.Resolution.Found -> {
                    detectedAtMs = System.currentTimeMillis()
                    _detectedVideo.value = resolution.video
                }
                // Sin esto el botón simplemente no aparecía y no se sabía por qué
                is PageVideoResolver.Resolution.Failed -> _events.emit(BrowserEvent.ShowError(resolution.message))
            }
        }
    }

    /** Un archivo o <track> de subtítulos que pidió el player. */
    fun onSubtitleDetected(track: SubtitleTrack) {
        viewModelScope.launch {
            val known = pageSubtitles.containsKey(track.url)
            // El <track> trae idioma y nombre: gana sobre el mismo archivo visto en la red
            if ((!known && pageSubtitles.size < MAX_PAGE_SUBTITLES) || (known && track.language != null)) {
                pageSubtitles[track.url] = track
            }
        }
    }

    fun onVideoDetected(videoUrl: VideoUrl) {
        // En YouTube/VK manda el stream resuelto: lo que se ve en la red es parcial o cifrado
        if (resolvedPage != null && _uiState.value.currentUrl == resolvedPage) return
        if (isSegmentOrAuxiliary(videoUrl.url)) return

        // La decisión se toma en el hilo principal: llegan detecciones desde IO y desde el bridge JS.
        viewModelScope.launch {
            val current = _detectedVideo.value
            val now = System.currentTimeMillis()
            if (current != null) {
                if (current.url == videoUrl.url) {
                    // Misma URL: preferir la versión interceptada, que trae Referer/User-Agent
                    if (current.headers.isEmpty() && videoUrl.headers.isNotEmpty()) {
                        _detectedVideo.value = videoUrl.copy(sourceFrame = current.sourceFrame ?: videoUrl.sourceFrame)
                    }
                    return@launch
                }
                if (priority(videoUrl.type) < priority(current.type)) return@launch
                // Tras el master el player pide las variantes y la pista de audio (.m3u8 también):
                // si reemplazamos el master por la de audio, el TV recibiría un video sin imagen.
                val isSameHlsLoad = current.type == StreamType.HLS && videoUrl.type == StreamType.HLS &&
                    now - detectedAtMs < HLS_GROUPING_WINDOW_MS
                if (isSameHlsLoad) return@launch
            }
            detectedAtMs = now
            _detectedVideo.value = videoUrl
        }
    }

    /**
     * La página usa [url] en un <audio> (música de fondo): si ya se había tomado como el video
     * (el pedido de red puede llegar antes que el aviso del script), se descarta.
     */
    fun onAudioOnly(url: String) {
        viewModelScope.launch {
            if (_detectedVideo.value?.url == url) clearDetectedVideo()
        }
    }

    /** Página en la que ya se avisó que el video no se puede mandar (un aviso por página). */
    private var unsupportedWarnedPage: String? = null

    /**
     * El player de la página trae el video de una forma que no se puede mandar a la tele (p.ej. un
     * WebSocket sin MPEG-TS). Sin el aviso el botón no aparecía y parecía que Castly se había roto.
     */
    fun onUnsupportedPlayer() {
        viewModelScope.launch {
            val page = _uiState.value.currentUrl
            if (page == unsupportedWarnedPage) return@launch
            unsupportedWarnedPage = page
            _events.emit(BrowserEvent.ShowError(UNSUPPORTED_PLAYER_MESSAGE))
        }
    }

    /**
     * El WebSocket gana: solo se avisa cuando ya está trayendo video, y en esas páginas los .m3u8
     * que aparecen en el JSON de la página suelen estar muertos (sportplus.watch).
     */
    private fun priority(type: StreamType): Int = when (type) {
        StreamType.WEBSOCKET -> 4
        StreamType.HLS -> 3
        StreamType.MP4 -> 2
        StreamType.DASH -> 1
        StreamType.UNKNOWN -> 0
    }

    /** Segmentos, claves y subtítulos de un stream: nunca son "el video" a castear. */
    private fun isSegmentOrAuxiliary(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return SEGMENT_EXTENSIONS.any { path.endsWith(it) }
    }

    fun onPageStateChanged(state: PageState) {
        viewModelScope.launch {
            when (state) {
                is PageState.Loading -> {
                    // Página nueva: el video detectado era de la anterior. Se decide acá y no en la UI
                    // para respetar el orden con las detecciones que llegan durante la carga.
                    // Un .m3u8 abierto directo se detecta antes de que llegue este Loading: si el video
                    // detectado es la misma página, no se borra (C-3)
                    if (state.url != null && state.url != _uiState.value.currentUrl) {
                        if (_detectedVideo.value?.url != state.url) clearDetectedVideo()
                        pageSubtitles.clear()
                    }
                    _uiState.value = _uiState.value.copy(
                        isLoading = true,
                        currentUrl = state.url ?: _uiState.value.currentUrl
                    )
                    checkIfFavorite(state.url ?: _uiState.value.currentUrl)
                    resolvePageVideo(_uiState.value.currentUrl)
                }
                is PageState.Finished -> {
                    _uiState.value = _uiState.value.copy(
                        isLoading = false,
                        currentUrl = state.url ?: _uiState.value.currentUrl
                    )
                    checkIfFavorite(state.url ?: _uiState.value.currentUrl)
                }
                is PageState.HistoryUpdated -> {
                    _uiState.value = _uiState.value.copy(
                        currentUrl = state.url ?: _uiState.value.currentUrl,
                        canGoBack = state.canGoBack,
                        canGoForward = state.canGoForward
                    )
                    checkIfFavorite(_uiState.value.currentUrl)
                    resolvePageVideo(_uiState.value.currentUrl)
                }
                is PageState.Error -> {
                    _uiState.value = _uiState.value.copy(isLoading = false)
                    _events.emit(BrowserEvent.ShowError(state.message))
                }
            }
        }
    }

    private fun checkIfFavorite(url: String) {
        viewModelScope.launch {
            // Un chequeo simple si la url está en la base de datos
            val favs = repository.observeAll().firstOrNull() ?: emptyList()
            _isCurrentUrlFavorite.value = favs.any { it.url == url }
        }
    }

    fun toggleFavorite(title: String) {
        val url = _uiState.value.currentUrl
        if (url.isEmpty()) return

        viewModelScope.launch {
            if (_isCurrentUrlFavorite.value) {
                // Por URL: los sitios precargados tienen ids propios ("mi-sitio"), no url.hashCode()
                repository.deleteFavoriteByUrl(url)
                _isCurrentUrlFavorite.value = false
            } else {
                repository.addFavorite(title, url, FavoriteCategory.PELICULAS) // Default category
                _isCurrentUrlFavorite.value = true
            }
        }
    }

    fun clearDetectedVideo() {
        _detectedVideo.value = null
        detectedAtMs = 0L
    }

    fun onCastDeviceSelected(deviceId: String, pageTitle: String?, choice: StreamChoice? = null) {
        val video = videoToCast(pageTitle) ?: return
        viewModelScope.launch { _events.emit(BrowserEvent.StartCasting(video, deviceId, choice)) }
    }

    /** Mientras el TV ya muestra algo, el video de esta página va a la cola. */
    fun onAddToQueue(pageTitle: String?) {
        val video = videoToCast(pageTitle) ?: return
        viewModelScope.launch {
            val size = CastQueue.add(video)
            _events.emit(BrowserEvent.ShowError(if (size < 0) "Ya está en la cola" else "Agregado a la cola ($size en espera)"))
        }
    }

    /** El video detectado con todo lo que hace falta para mandarlo: título, página y subtítulos. */
    private fun videoToCast(pageTitle: String?): VideoUrl? {
        val video = _detectedVideo.value ?: return null
        val title = pageTitle?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("http") } ?: video.title
        val page = _uiState.value.currentUrl.takeIf { it.isNotBlank() }
        val subtitles = (video.subtitles + pageSubtitles.values).distinctBy { it.url }
        return video.copy(title = title, pageUrl = page, subtitles = subtitles)
    }

    /**
     * Botón de enviar: si la última TV usada está prendida, se manda directo ahí (y se avisa, con
     * opción de cambiarla); si no, o si está apagado en Ajustes, se muestra la lista de TVs.
     */
    fun onCastButton(pageTitle: String?) {
        if (_checkingTv.value) return
        viewModelScope.launch {
            // Ver si la última TV está prendida tarda 1 a 3 s: el botón lo muestra (UI-Feed)
            _checkingTv.value = true
            val device = try {
                if (AppSettings.castToLastTv.value) withContext(Dispatchers.IO) { CastManager.lastTvIfReachable() } else null
            } finally {
                _checkingTv.value = false
            }
            if (device == null) {
                _events.emit(BrowserEvent.ChooseTv)
            } else {
                onCastDeviceSelected(device.id, pageTitle)
                _events.emit(BrowserEvent.SentToLastTv(device.friendlyName))
            }
        }
    }
}

private const val HLS_GROUPING_WINDOW_MS = 8_000L
internal const val UNSUPPORTED_PLAYER_MESSAGE =
    "Esta página pasa el video de una forma que todavía no se puede mandar a la tele. Probá con otra página u otro canal del mismo partido."
private const val MAX_PAGE_SUBTITLES = 12
private val SEGMENT_EXTENSIONS = listOf(".ts", ".m4s", ".m4a", ".m4v", ".aac", ".key", ".vtt", ".webvtt", ".srt")

data class BrowserUiState(
    val currentUrl: String = "",
    val isLoading: Boolean = false,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
)

sealed class BrowserEvent {
    data class ShowError(val message: String) : BrowserEvent()
    data class StartCasting(val video: VideoUrl, val deviceId: String, val choice: StreamChoice? = null) : BrowserEvent()
    /** No hay una TV recordada que conteste: elegir de la lista. */
    data object ChooseTv : BrowserEvent()
    /** Se mandó directo a la última TV usada. */
    data class SentToLastTv(val deviceName: String) : BrowserEvent()
}
