package com.personal.castly.ui.browser

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.personal.castly.cast.CastManager
import com.personal.castly.core.resolver.PageVideoResolver
import com.personal.castly.core.sniffer.BrowserIdentity
import com.personal.castly.core.sniffer.PageState
import com.personal.castly.core.sniffer.SubtitleTrack
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.StreamChoice
import com.personal.castly.data.db.FavoriteCategory
import com.personal.castly.data.history.CastQueue
import com.personal.castly.data.repository.FavoritesRepository
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.data.settings.EpisodeSupport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * ViewModel del Browser con múltiples pestañas aisladas. Centraliza:
 * - Pestañas abiertas y modo sitio de escritorio por pestaña
 * - Estado visual de la página activa (URL, loading, canGoBack/Forward)
 * - Videos detectados por pestaña y eventos de casting
 */
class BrowserViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = FavoritesRepository(application)
    private val tabManager = BrowserTabManager()
    private val resolveJobs = HashMap<String, Job>()

    private val _tabs = MutableStateFlow<List<BrowserTabSummary>>(emptyList())
    val tabs: StateFlow<List<BrowserTabSummary>> = _tabs.asStateFlow()

    private val _activeTabId = MutableStateFlow("")
    val activeTabId: StateFlow<String> = _activeTabId.asStateFlow()

    private val _desktopMode = MutableStateFlow(false)
    val desktopMode: StateFlow<Boolean> = _desktopMode.asStateFlow()

    private val _uiState = MutableStateFlow(BrowserUiState())
    val uiState: StateFlow<BrowserUiState> = _uiState.asStateFlow()

    private val _detectedVideos = MutableStateFlow<List<VideoUrl>>(emptyList())
    val detectedVideos: StateFlow<List<VideoUrl>> = _detectedVideos.asStateFlow()

    private val _detectedVideo = MutableStateFlow<VideoUrl?>(null)
    val detectedVideo: StateFlow<VideoUrl?> = _detectedVideo.asStateFlow()

    // Con buffer: un evento no espera a que se cierre el snackbar anterior (C-2)
    private val _events = MutableSharedFlow<BrowserEvent>(extraBufferCapacity = 8)
    val events = _events.asSharedFlow()

    private val _isCurrentUrlFavorite = MutableStateFlow(false)
    val isCurrentUrlFavorite: StateFlow<Boolean> = _isCurrentUrlFavorite.asStateFlow()

    private val _checkingTv = MutableStateFlow(false)
    /** Buscando la última TV después de tocar «Enviar al TV». */
    val checkingTv: StateFlow<Boolean> = _checkingTv.asStateFlow()

    private val _resolving = MutableStateFlow(false)
    /** Se está sacando el video de una página de YouTube/VK/Dailymotion/Vimeo. */
    val resolving: StateFlow<Boolean> = _resolving.asStateFlow()

    private fun desktopUa(): String = BrowserIdentity.desktopUserAgent(getApplication())

    private fun withTabUserAgent(video: VideoUrl, tab: BrowserTabRecord): VideoUrl {
        if (!tab.desktopMode) return video
        if (video.headers.keys.any { it.equals("User-Agent", ignoreCase = true) }) return video
        return video.copy(headers = video.headers + ("User-Agent" to desktopUa()))
    }

    private fun syncTabList() {
        _tabs.value = tabManager.summaries()
    }

    private fun syncActiveTabFlows() {
        val active = tabManager.activeTabOrNull()
        _activeTabId.value = active?.id.orEmpty()
        _desktopMode.value = active?.desktopMode ?: false
        _uiState.value = if (active == null) {
            BrowserUiState()
        } else {
            BrowserUiState(
                currentUrl = active.url,
                isLoading = active.isLoading,
                loadingProgress = active.loadingProgress,
                canGoBack = active.canGoBack,
                canGoForward = active.canGoForward
            )
        }
        _detectedVideos.value = active?.catalog?.videos.orEmpty()
        _detectedVideo.value = active?.catalog?.active
        _resolving.value = active?.resolving ?: false
        syncTabList()
        if (active != null) checkIfFavorite(active.url) else _isCurrentUrlFavorite.value = false
    }

    private fun syncTabState(tabId: String) {
        if (tabId == tabManager.activeId) {
            val active = tabManager.activeTabOrNull() ?: return
            _desktopMode.value = active.desktopMode
            _uiState.value = BrowserUiState(
                currentUrl = active.url,
                isLoading = active.isLoading,
                loadingProgress = active.loadingProgress,
                canGoBack = active.canGoBack,
                canGoForward = active.canGoForward
            )
            _detectedVideos.value = active.catalog.videos
            _detectedVideo.value = active.catalog.active
            _resolving.value = active.resolving
        }
        syncTabList()
    }

    fun ensureInitialTab(initialUrl: String): String {
        val hadTabs = tabManager.count() > 0
        val tab = tabManager.ensureInitialTab(initialUrl)
        if (!hadTabs) syncActiveTabFlows()
        return tab.id
    }

    fun isTabDesktopMode(tabId: String): Boolean = tabManager.tab(tabId)?.desktopMode ?: false

    fun openNewTab(url: String, desktopMode: Boolean = false): String? {
        val created = tabManager.openTab(url, desktopMode = desktopMode, select = true)
        if (created == null) {
            viewModelScope.launch {
                _events.emit(BrowserEvent.ShowError("Máximo ${BrowserTabManager.MAX_TABS} pestañas abiertas"))
            }
            return null
        }
        syncActiveTabFlows()
        return created.id
    }

    fun selectTab(tabId: String) {
        if (tabManager.selectTab(tabId)) {
            syncActiveTabFlows()
        }
    }

    /** Cambia a la pestaña adyacente ([delta] = -1 anterior, +1 siguiente) con vuelta circular. */
    fun switchAdjacentTab(delta: Int): Boolean {
        val list = tabManager.summaries()
        if (list.size <= 1) return false
        val curIdx = list.indexOfFirst { it.id == tabManager.activeId }.takeIf { it >= 0 } ?: 0
        val nextIdx = (curIdx + delta).mod(list.size)
        return if (tabManager.selectTab(list[nextIdx].id)) {
            syncActiveTabFlows()
            true
        } else {
            false
        }
    }

    fun onProgressChanged(tabId: String, progress: Int) {
        val clamped = progress.coerceIn(0, 100)
        val tab = tabManager.tab(tabId) ?: return
        if (tab.loadingProgress == clamped) return
        tab.loadingProgress = clamped
        if (tabId == tabManager.activeId) {
            _uiState.value = _uiState.value.copy(loadingProgress = clamped)
        }
    }

    /** Cierra [tabId]. Devuelve true si era la última pestaña y hay que volver al inicio. */
    fun closeTab(tabId: String): Boolean {
        resolveJobs.remove(tabId)?.cancel()
        return when (tabManager.closeTab(tabId)) {
            is TabCloseOutcome.ClosedLast -> {
                syncActiveTabFlows()
                true
            }
            is TabCloseOutcome.Switched -> {
                syncActiveTabFlows()
                false
            }
            TabCloseOutcome.NotFound -> false
        }
    }

    fun toggleDesktopMode(tabId: String = _activeTabId.value): Boolean {
        val enabled = tabManager.toggleDesktopMode(tabId) ?: return _desktopMode.value
        resolveJobs.remove(tabId)?.cancel()
        tabManager.tab(tabId)?.let { tab ->
            tab.resolvedPage = null
            tab.resolving = false
            tab.catalog.clear()
            tab.pageSubtitles.clear()
        }
        syncTabState(tabId)
        return enabled
    }

    fun onTitleChanged(tabId: String, title: String?) {
        val clean = title?.trim().orEmpty()
        viewModelScope.launch {
            val tab = tabManager.tab(tabId) ?: return@launch
            if (clean.isNotEmpty() && tab.title != clean) {
                tab.title = clean
                syncTabList()
            }
        }
    }

    /**
     * YouTube y VK no muestran el video en la red: al abrir la página de un video se pide el
     * stream real. En un SPA (YouTube) cambiar de video no recarga la página, solo la URL.
     */
    private fun resolvePageVideo(tab: BrowserTabRecord, pageUrl: String) {
        if (pageUrl == tab.resolvedPage) return
        val previous = tab.resolvedPage
        if (previous != null) {
            tab.resolvedPage = null
            resolveJobs.remove(tab.id)?.cancel()
            tab.resolving = false
            // El video resuelto era de la página anterior
            if (tab.catalog.videos.any { it.pageUrl == previous }) {
                tab.catalog.clear()
            }
            syncTabState(tab.id)
        }
        val site = PageVideoResolver.siteOf(pageUrl) ?: return
        if (site == PageVideoResolver.Site.YOUTUBE) return  // YouTube no se resuelve (términos de uso)
        tab.resolvedPage = pageUrl
        resolveJobs[tab.id] = viewModelScope.launch {
            tab.resolving = true
            syncTabState(tab.id)
            val resolution = try {
                PageVideoResolver.resolve(pageUrl)
            } finally {
                if (tabManager.tab(tab.id) === tab && tab.resolvedPage == pageUrl) {
                    tab.resolving = false
                    syncTabState(tab.id)
                }
            }
            if (tabManager.tab(tab.id) !== tab || tab.resolvedPage != pageUrl) return@launch
            when (resolution) {
                is PageVideoResolver.Resolution.Found -> {
                    tab.catalog.setResolved(resolution.video, System.currentTimeMillis())
                    syncTabState(tab.id)
                }
                // Sin esto el botón simplemente no aparecía y no se sabía por qué
                is PageVideoResolver.Resolution.Failed -> {
                    tab.resolvedPage = null
                    if (tab.id == tabManager.activeId) {
                        _events.emit(BrowserEvent.ShowError(resolution.message))
                    }
                }
            }
        }
    }

    /** El usuario eligió manualmente uno de los videos detectados en la pestaña activa. */
    fun selectDetectedVideo(url: String) {
        val active = tabManager.activeTabOrNull() ?: return
        if (active.catalog.select(url)) syncTabState(active.id)
    }

    /** Descarta un stream puntual de la lista de videos detectados en la pestaña. */
    fun removeDetectedVideo(url: String, tabId: String = _activeTabId.value) {
        val tab = tabManager.tab(tabId) ?: return
        if (tab.catalog.remove(url)) syncTabState(tab.id)
    }

    /** Vacía la lista de videos (y subtítulos capturados) de la pestaña, p. ej. al limpiar o recargar. */
    fun clearDetectedVideos(tabId: String = _activeTabId.value, resetResolved: Boolean = false) {
        val tab = tabManager.tab(tabId) ?: return
        tab.catalog.clear()
        tab.pageSubtitles.clear()
        if (resetResolved) {
            resolveJobs.remove(tabId)?.cancel()
            tab.resolvedPage = null
            tab.resolving = false
        }
        syncTabState(tab.id)
    }

    /** Un archivo o <track> de subtítulos que pidió el player. */
    fun onSubtitleDetected(tabId: String, track: SubtitleTrack) {
        viewModelScope.launch {
            val tab = tabManager.tab(tabId) ?: return@launch
            val known = tab.pageSubtitles.containsKey(track.url)
            // El <track> o la configuración del player traen idioma o nombre: ganan sobre el mismo archivo visto en la red
            if ((!known && tab.pageSubtitles.size < MAX_PAGE_SUBTITLES) || (known && (track.language != null || track.label != null))) {
                tab.pageSubtitles[track.url] = track
            }
        }
    }

    fun onSubtitleDiscarded(tabId: String, url: String) {
        viewModelScope.launch { tabManager.tab(tabId)?.pageSubtitles?.remove(url) }
    }

    /** Un pedido de red puede haber llegado antes que el playlist que lo nombra: se saca de la lista. */
    fun onPlaylistParts(tabId: String, urls: Set<String>) {
        viewModelScope.launch {
            val tab = tabManager.tab(tabId) ?: return@launch
            tab.pageSubtitles.keys.removeAll(urls)
            if (tab.catalog.removeAll(urls)) syncTabState(tabId)
        }
    }

    fun onVideoDetected(tabId: String, videoUrl: VideoUrl, tabUserAgent: String? = null) {
        if (isSegmentOrAuxiliary(videoUrl.url)) return

        // La decisión se toma en el hilo principal: llegan detecciones desde IO y desde el bridge JS.
        viewModelScope.launch {
            val tab = tabManager.tab(tabId) ?: return@launch
            // En YouTube/VK manda el stream resuelto: lo que se ve en la red es parcial o cifrado
            if (tab.resolvedPage != null && tab.url == tab.resolvedPage) return@launch
            val ua = tabUserAgent ?: if (tab.desktopMode) desktopUa() else null
            val enriched = if (ua != null && videoUrl.headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                videoUrl.copy(headers = videoUrl.headers + ("User-Agent" to ua))
            } else {
                videoUrl
            }
            if (tab.catalog.onDetected(enriched, System.currentTimeMillis())) {
                syncTabState(tabId)
            }
        }
    }

    /**
     * La página usa [url] en un <audio> (música de fondo): si ya se había tomado como el video
     * (el pedido de red puede llegar antes que el aviso del script), se descarta.
     */
    fun onAudioOnly(tabId: String, url: String) {
        viewModelScope.launch {
            val tab = tabManager.tab(tabId) ?: return@launch
            if (tab.catalog.remove(url)) syncTabState(tabId)
        }
    }

    /**
     * El player de la página trae el video de una forma que no se puede mandar a la tele (p.ej. un
     * WebSocket sin MPEG-TS). Sin el aviso el botón no aparecía y parecía que Castly se había roto.
     */
    fun onUnsupportedPlayer(tabId: String) {
        viewModelScope.launch {
            val tab = tabManager.tab(tabId) ?: return@launch
            val page = tab.url
            if (page == tab.unsupportedWarnedPage) return@launch
            tab.unsupportedWarnedPage = page
            if (tabId == tabManager.activeId) {
                _events.emit(BrowserEvent.ShowError(UNSUPPORTED_PLAYER_MESSAGE))
            }
        }
    }

    /** La página [page] de la pestaña, que tiene un video, enlaza al próximo capítulo ([next]). */
    fun onNextEpisodeFound(tabId: String, page: String, next: String) {
        val tab = tabManager.tab(tabId) ?: return
        if (PageVideoResolver.siteOf(page) != null) return // VK, Dailymotion y Vimeo no enlazan capítulos
        tab.nextEpisode = page to next
        AppSettings.setEpisodeSite(page, EpisodeSupport.FOUND)
        CastManager.onNextEpisodeFound(page, next)
    }

    /** Segmentos, claves y subtítulos de un stream: nunca son "el video" a castear. */
    private fun isSegmentOrAuxiliary(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return SEGMENT_EXTENSIONS.any { path.endsWith(it) }
    }

    fun onPageStateChanged(tabId: String, state: PageState) {
        viewModelScope.launch {
            val tab = tabManager.tab(tabId) ?: return@launch
            when (state) {
                is PageState.Loading -> {
                    // Página nueva: el video detectado era de la anterior. Se decide acá y no en la UI
                    // para respetar el orden con las detecciones que llegan durante la carga.
                    // Un .m3u8 abierto directo se detecta antes de que llegue este Loading: si el video
                    // detectado es la misma página, no se borra (C-3)
                    val directMatch = state.url != null && tab.catalog.videos.any { it.url == state.url }
                    if (shouldClearCatalogOnNavigation(tab.url, state.url, isReload = false, hasDirectVideoMatch = directMatch)) {
                        tab.catalog.clear()
                        tab.pageSubtitles.clear()
                        tab.title = ""
                    }
                    tab.isLoading = true
                    tab.loadingProgress = 12
                    if (state.url != null) tab.url = state.url
                    syncTabState(tabId)
                    if (tabId == tabManager.activeId) checkIfFavorite(tab.url)
                    resolvePageVideo(tab, tab.url)
                }
                is PageState.Finished -> {
                    tab.isLoading = false
                    tab.loadingProgress = 100
                    if (state.url != null) tab.url = state.url
                    syncTabState(tabId)
                    if (tabId == tabManager.activeId) checkIfFavorite(tab.url)
                }
                is PageState.HistoryUpdated -> {
                    val directMatch = state.url != null && tab.catalog.videos.any { it.url == state.url }
                    val shouldClear = shouldClearCatalogOnNavigation(
                        previousUrl = tab.url,
                        nextUrl = state.url,
                        isReload = state.isReload,
                        hasDirectVideoMatch = directMatch
                    )
                    if (shouldClear) {
                        tab.catalog.clear()
                        tab.pageSubtitles.clear()
                        if (state.isReload) {
                            resolveJobs.remove(tab.id)?.cancel()
                            tab.resolvedPage = null
                            tab.resolving = false
                        }
                    }
                    if (state.url != null) tab.url = state.url
                    tab.canGoBack = state.canGoBack
                    tab.canGoForward = state.canGoForward
                    syncTabState(tabId)
                    if (tabId == tabManager.activeId) checkIfFavorite(tab.url)
                    resolvePageVideo(tab, tab.url)
                }
                is PageState.Error -> {
                    tab.isLoading = false
                    syncTabState(tabId)
                    if (tabId == tabManager.activeId) {
                        _events.emit(BrowserEvent.ShowError(state.message))
                    }
                }
            }
        }
    }

    private fun checkIfFavorite(url: String) {
        viewModelScope.launch {
            val target = FavoritesRepository.normalizeUrl(url)
            val favs = repository.observeAll().firstOrNull() ?: emptyList()
            if (tabManager.activeTabOrNull()?.url == url) {
                _isCurrentUrlFavorite.value = favs.any { FavoritesRepository.normalizeUrl(it.url) == target }
            }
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

    fun onCastDeviceSelected(
        deviceId: String,
        pageTitle: String?,
        choice: StreamChoice? = null,
        tabId: String = _activeTabId.value
    ): VideoUrl? {
        val video = videoToCast(pageTitle, tabId = tabId) ?: return null
        viewModelScope.launch { _events.emit(BrowserEvent.StartCasting(video, deviceId, choice)) }
        return video
    }

    /** Agrega un video (el activo o uno elegido de la hoja de detectados) a la cola de reproducción. */
    fun onAddToQueue(
        pageTitle: String?,
        baseVideo: VideoUrl? = null,
        tabId: String = _activeTabId.value
    ) {
        val video = videoToCast(pageTitle, baseVideo = baseVideo, tabId = tabId) ?: return
        viewModelScope.launch {
            val message = when (val size = CastQueue.add(video)) {
                CastQueue.DUPLICATE -> "Ya está en la cola"
                CastQueue.FULL -> "La cola está llena (máximo ${CastQueue.MAX_ITEMS} videos)"
                else -> "Agregado a la cola ($size en espera)"
            }
            _events.emit(BrowserEvent.ShowError(message))
        }
    }

    /** El video detectado con todo lo que hace falta para mandarlo: título, página, subtítulos y UA. */
    fun videoToCast(
        pageTitle: String?,
        baseVideo: VideoUrl? = null,
        tabUserAgent: String? = null,
        tabId: String = _activeTabId.value
    ): VideoUrl? {
        val tab = tabManager.tab(tabId) ?: tabManager.activeTabOrNull()
        val raw = baseVideo ?: tab?.catalog?.active ?: _detectedVideo.value ?: return null
        val withUa = when {
            tabUserAgent != null && raw.headers.keys.none { it.equals("User-Agent", ignoreCase = true) } ->
                raw.copy(headers = raw.headers + ("User-Agent" to tabUserAgent))
            tab != null -> withTabUserAgent(raw, tab)
            else -> raw
        }
        // Algunos sitios cambian de video sin recargar y el título de la pestaña puede ser el del anterior
        val resolved = withUa.title != null && PageVideoResolver.siteOf(withUa.pageUrl) != null
        val effectiveTitle = withUa.title.takeIf { resolved }
            ?: pageTitle?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("http") }
            ?: tab?.title?.takeIf { it.isNotEmpty() && !it.startsWith("http") }
            ?: withUa.title
        val page = withUa.pageUrl.takeIf { resolved }
            ?: tab?.url?.takeIf { it.isNotBlank() } ?: _uiState.value.currentUrl.takeIf { it.isNotBlank() }
        val subtitles = (withUa.subtitles + tab?.pageSubtitles?.values.orEmpty()).distinctBy { it.url }
        val next = withUa.nextPage ?: tab?.nextEpisode?.takeIf { it.first == page }?.second
        return withUa.copy(title = effectiveTitle, pageUrl = page, subtitles = subtitles, nextPage = next)
    }

    /**
     * Botón de enviar: si la última TV usada está prendida, se manda directo ahí (y se avisa, con
     * opción de cambiarla); si no, o si está apagado en Ajustes, se muestra la lista de TVs.
     */
    fun onCastButton(pageTitle: String?) {
        if (_checkingTv.value) return
        val tabId = _activeTabId.value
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
                val video = onCastDeviceSelected(device.id, pageTitle, tabId = tabId)
                if (video != null) {
                    _events.emit(BrowserEvent.SentToLastTv(device.friendlyName))
                }
            }
        }
    }

    override fun onCleared() {
        resolveJobs.values.forEach { it.cancel() }
        resolveJobs.clear()
        super.onCleared()
    }
}

internal const val UNSUPPORTED_PLAYER_MESSAGE =
    "Esta página entrega el video en un formato que todavía no se puede enviar al TV. Probá con otra fuente o página."
private const val MAX_PAGE_SUBTITLES = 12
private val SEGMENT_EXTENSIONS = listOf(".ts", ".m4s", ".m4a", ".m4v", ".aac", ".key", ".vtt", ".webvtt", ".srt")

data class BrowserUiState(
    val currentUrl: String = "",
    val isLoading: Boolean = false,
    val loadingProgress: Int = 0,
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
