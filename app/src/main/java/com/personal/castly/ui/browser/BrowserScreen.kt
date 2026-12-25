package com.personal.castly.ui.browser

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.personal.castly.cast.CastManager
import com.personal.castly.cast.CastSessionState
import com.personal.castly.core.sniffer.BrowserIdentity
import com.personal.castly.core.sniffer.RequestLog
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.ui.components.MiniPlayer
import com.personal.castly.ui.components.REMOTE_PANEL_WIDTH
import com.personal.castly.ui.components.fitsRemotePanel
import com.personal.castly.ui.theme.Castly
import com.personal.castly.ui.theme.tabular
import com.personal.castly.ui.tour.LocalTour
import com.personal.castly.ui.tour.TourTarget
import com.personal.castly.ui.tour.tourTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private class FullscreenWebViewState {
    var view by mutableStateOf<View?>(null)
    var callback by mutableStateOf<WebChromeClient.CustomViewCallback?>(null)

    fun show(customView: View?, customCallback: WebChromeClient.CustomViewCallback?) {
        callback?.onCustomViewHidden()
        if (customView == null) {
            clearRefs()
            customCallback?.onCustomViewHidden()
        } else {
            view = customView
            callback = customCallback
        }
    }

    fun dismiss() {
        val cb = callback
        clearRefs()
        cb?.onCustomViewHidden()
    }

    fun clearRefs() {
        view = null
        callback = null
    }
}

private data class BrowserSyncSnapshot(
    val detectedVideosEmpty: Boolean,
    val hasDetectedVideo: Boolean,
    val isCasting: Boolean,
    val castFailure: Any?,
    val diagnostics: Boolean,
    val currentUrl: String
)

private data class BrowserColumnState(
    val resolvedTabId: String,
    val activeHolder: TabWebViewHolder,
    val activeRenderGen: Int,
    val uiState: BrowserUiState,
    val isFavorite: Boolean,
    val tabCount: Int,
    val desktopMode: Boolean,
    val detectedVideo: VideoUrl?,
    val detectedVideoCount: Int,
    val resolving: Boolean,
    val checkingTv: Boolean,
    val castSession: CastSessionState,
    val remoteDocked: Boolean,
    val diagnostics: Boolean,
    val adBlockEnabled: Boolean,
    val adBlockPausedSites: Set<String>
)

@Composable
fun BrowserScreen(
    initialUrl: String?,
    onNavigateUp: () -> Unit,
    viewModel: BrowserViewModel = viewModel()
) {
    val context = LocalContext.current
    val initialTarget = remember(initialUrl) { initialUrl ?: AppSettings.searchEngine.value.homeUrl }
    // Si Android cerró la app en segundo plano, se vuelve a la página en la que estaba y no a la inicial
    var savedActiveUrl by rememberSaveable { mutableStateOf<String?>(null) }
    val ensuredInitialTabId = remember { viewModel.ensureInitialTab(savedActiveUrl ?: initialTarget) }

    val tabs by viewModel.tabs.collectAsStateWithLifecycle()
    val activeTabId by viewModel.activeTabId.collectAsStateWithLifecycle()
    val desktopMode by viewModel.desktopMode.collectAsStateWithLifecycle()
    val resolvedTabId = activeTabId.ifEmpty { ensuredInitialTabId }

    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val isFavorite by viewModel.isCurrentUrlFavorite.collectAsStateWithLifecycle()
    val detectedVideo by viewModel.detectedVideo.collectAsStateWithLifecycle()
    val detectedVideos by viewModel.detectedVideos.collectAsStateWithLifecycle()
    val resolving by viewModel.resolving.collectAsStateWithLifecycle()
    val checkingTv by viewModel.checkingTv.collectAsStateWithLifecycle()
    val askNotificationsThen = rememberNotificationPermissionRequester(context)
    val castSession by CastManager.sessionState.collectAsStateWithLifecycle()
    val castFailure by CastManager.failure.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val sheets = remember { BrowserSheetFlags() }
    val tour = LocalTour.current
    val diagnostics by AppSettings.diagnosticsMode.collectAsStateWithLifecycle()
    val adBlockEnabled by AppSettings.adBlockEnabled.collectAsStateWithLifecycle()
    val adBlockPausedSites by AppSettings.adBlockPausedSites.collectAsStateWithLifecycle()
    val actionScope = rememberCoroutineScope()

    val pool = remember { TabPoolState(mutableStateMapOf(), mutableStateMapOf(), mutableStateMapOf()) }
    // Pantalla completa del player de la página (UI-FS)
    val fullscreen = remember { FullscreenWebViewState() }

    BrowserUiSyncEffects(
        snapshot = BrowserSyncSnapshot(
            detectedVideosEmpty = detectedVideos.isEmpty(),
            hasDetectedVideo = detectedVideo != null,
            isCasting = castSession.isCasting,
            castFailure = castFailure,
            diagnostics = diagnostics,
            currentUrl = uiState.currentUrl
        ),
        sheets = sheets,
        onSaveActiveUrl = { savedActiveUrl = it }
    )

    val (activeHolder, activeRenderGen) = rememberActiveTabHolder(
        resolvedTabId = resolvedTabId,
        tabs = tabs,
        initialTarget = initialTarget,
        pool = pool,
        viewModel = viewModel,
        callbacks = TabWebViewCallbacks(
            onShowFullscreen = fullscreen::show,
            onHideFullscreen = fullscreen::clearRefs,
            onRenderGone = { tabId, holderRef, lastUrl ->
                if (pool.tabHolders[tabId] === holderRef) pool.tabHolders.remove(tabId)
                fullscreen.clearRefs()
                val fallback = lastUrl ?: viewModel.tabs.value.firstOrNull { it.id == tabId }?.url
                if (!fallback.isNullOrBlank()) pool.restoreUrls[tabId] = fallback
                pool.renderGenerations[tabId] = holderRef.renderGeneration + 1
            }
        )
    )

    BrowserTabEffects(
        pool = pool,
        active = ActiveTabContext(resolvedTabId, activeHolder, tabs, uiState, detectedVideo, castSession.isCasting),
        viewModel = viewModel,
        onClearFullscreen = { if (fullscreen.view != null) fullscreen.dismiss() },
        onResetFullscreenRefs = fullscreen::clearRefs
    )
    BrowserEventsEffect(viewModel, snackbarHostState, onChooseTv = { sheets.showCast = true }, onSentToLastTv = { sheets.showRemote = true })

    BackHandler(enabled = uiState.canGoBack && fullscreen.view == null) {
        if (activeHolder.webView.canGoBack()) activeHolder.webView.goBack() else onNavigateUp()
    }

    // En una tablet el control remoto queda fijo al lado de la página
    val fitsPanel = fitsRemotePanel()
    LaunchedEffect(castSession.isCasting, fitsPanel) {
        if (castSession.isCasting && fitsPanel && tour.step == null) sheets.showRemote = true
    }
    val remoteDocked = fitsPanel && sheets.showRemote && castSession.isCasting && tour.step == null

    val columnState = BrowserColumnState(
        resolvedTabId, activeHolder, activeRenderGen, uiState, isFavorite, tabs.size.coerceAtLeast(1),
        desktopMode, detectedVideo, detectedVideos.size, resolving, checkingTv, castSession,
        remoteDocked, diagnostics, adBlockEnabled, adBlockPausedSites
    )
    BrowserContentColumn(columnState, sheets, viewModel, snackbarHostState, actionScope, askNotificationsThen, onNavigateUp)
    BrowserOverlays(
        sheets = sheets,
        data = BrowserOverlayData(tabs, resolvedTabId, activeHolder, detectedVideo, detectedVideos, castSession, remoteDocked),
        viewModel = viewModel,
        snackbarHostState = snackbarHostState,
        actionScope = actionScope,
        askNotificationsThen = askNotificationsThen,
        onNavigateUp = onNavigateUp
    )
    fullscreen.view?.let { view -> BrowserFullscreenOverlay(view = view, onDismiss = fullscreen::dismiss) }
}

@Composable
private fun rememberNotificationPermissionRequester(context: Context): (() -> Unit) -> Unit {
    // Android 13+: la notificación del cast (con sus botones) necesita permiso. Se pide al primer envío,
    // que es cuando hace falta (NP-13); si se niega, el cast anda igual.
    var pendingAfterPermission by remember { mutableStateOf<(() -> Unit)?>(null) }
    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        pendingAfterPermission?.invoke()
        pendingAfterPermission = null
    }
    return { action ->
        val needed = Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
            context, Manifest.permission.POST_NOTIFICATIONS
        ) != PackageManager.PERMISSION_GRANTED
        if (needed) {
            pendingAfterPermission = action
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            action()
        }
    }
}

@Composable
private fun BrowserUiSyncEffects(
    snapshot: BrowserSyncSnapshot,
    sheets: BrowserSheetFlags,
    onSaveActiveUrl: (String) -> Unit
) {
    LaunchedEffect(snapshot.detectedVideosEmpty) {
        if (snapshot.detectedVideosEmpty) sheets.showDetectedVideos = false
    }
    LaunchedEffect(snapshot.isCasting) {
        if (!snapshot.isCasting) sheets.showRemote = false
    }
    LaunchedEffect(snapshot.castFailure) {
        if (snapshot.castFailure != null) sheets.showRemote = false
    }
    val tour = LocalTour.current
    DisposableEffect(tour) {
        onDispose { tour.videoFound = false }
    }
    LaunchedEffect(snapshot.hasDetectedVideo) { tour.videoFound = snapshot.hasDetectedVideo }
    LaunchedEffect(snapshot.diagnostics) { RequestLog.enabled = snapshot.diagnostics }
    LaunchedEffect(snapshot.currentUrl) {
        if (snapshot.currentUrl.isNotBlank()) onSaveActiveUrl(snapshot.currentUrl)
    }
}

@Composable
private fun BrowserEventsEffect(
    viewModel: BrowserViewModel,
    snackbarHostState: SnackbarHostState,
    onChooseTv: () -> Unit,
    onSentToLastTv: () -> Unit
) {
    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            when (event) {
                is BrowserEvent.ShowError -> launch {
                    snackbarHostState.currentSnackbarData?.dismiss()
                    snackbarHostState.showSnackbar(event.message, withDismissAction = true, duration = SnackbarDuration.Long)
                }
                is BrowserEvent.ChooseTv -> onChooseTv()
                // Abre directo el control remoto, donde está visible "Cambiar TV" sin quedar tapado por un Snackbar
                is BrowserEvent.SentToLastTv -> onSentToLastTv()
                is BrowserEvent.StartCasting -> {
                    val device = CastManager.getDevice(event.deviceId)
                    if (device == null) {
                        launch {
                            snackbarHostState.currentSnackbarData?.dismiss()
                            snackbarHostState.showSnackbar("El TV ya no está disponible, volvé a buscarlo")
                        }
                    } else {
                        // En el scope del CastManager: salir del navegador no debe cortar el cast a mitad
                        CastManager.startCast(device, event.video, event.choice)
                    }
                }
            }
        }
    }
}

@Composable
private fun BrowserContentColumn(
    state: BrowserColumnState,
    sheets: BrowserSheetFlags,
    viewModel: BrowserViewModel,
    snackbarHostState: SnackbarHostState,
    actionScope: CoroutineScope,
    askNotificationsThen: (() -> Unit) -> Unit,
    onNavigateUp: () -> Unit
) {
    val context = LocalContext.current
    val tour = LocalTour.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .safeDrawingPadding()
            .padding(end = if (state.remoteDocked) REMOTE_PANEL_WIDTH else 0.dp)
    ) {
        BrowserWebViewViewport(
            resolvedTabId = state.resolvedTabId,
            activeRenderGen = state.activeRenderGen,
            activeHolder = state.activeHolder,
            uiState = state.uiState,
            snackbarHostState = snackbarHostState,
            tourActive = tour.step != null,
            modifier = Modifier.weight(1f).fillMaxWidth()
        )

        AnimatedVisibility(visible = state.castSession.isCasting && !state.remoteDocked) {
            MiniPlayer(
                sessionState = state.castSession,
                onPlayPause = { if (state.castSession.isPlaying) CastManager.pause() else CastManager.play() },
                onStop = { CastManager.stop() },
                onClick = {
                    tour.onBarTapped()
                    sheets.showRemote = true
                },
                modifier = Modifier.tourTarget(TourTarget.MINI_PLAYER)
            )
        }

        // YouTube & co.: sacar el stream tarda uno o dos segundos
        AnimatedVisibility(
            visible = state.resolving && state.detectedVideo == null,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically()
        ) {
            VideoResolvingDockedBar()
        }

        AnimatedVisibility(
            visible = state.detectedVideo != null,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically()
        ) {
            state.detectedVideo?.let { activeVideo ->
                VideoDetectedDockedBar(
                    video = activeVideo,
                    videoCount = state.detectedVideoCount,
                    isCasting = state.castSession.isCasting,
                    checkingTv = state.checkingTv,
                    onOpenVideos = { sheets.showDetectedVideos = true },
                    onCastOrQueue = {
                        if (state.castSession.isCasting) {
                            viewModel.onAddToQueue(state.activeHolder.webView.title)
                        } else {
                            askNotificationsThen { viewModel.onCastButton(state.activeHolder.webView.title) }
                        }
                    }
                )
            }
        }

        BrowserBottomBarSection(
            context = context,
            state = state,
            sheets = sheets,
            viewModel = viewModel,
            snackbarHostState = snackbarHostState,
            actionScope = actionScope,
            onNavigateUp = onNavigateUp
        )
    }
}

@Composable
private fun BrowserBottomBarSection(
    context: Context,
    state: BrowserColumnState,
    sheets: BrowserSheetFlags,
    viewModel: BrowserViewModel,
    snackbarHostState: SnackbarHostState,
    actionScope: CoroutineScope,
    onNavigateUp: () -> Unit
) {
    val siteHost = remember(state.uiState.currentUrl) { AppSettings.normalizeSiteHost(state.uiState.currentUrl) }
    val adBlockPausedHere = remember(siteHost, state.adBlockPausedSites) {
        AppSettings.isSiteAdBlockPaused(siteHost, state.adBlockPausedSites)
    }
    val toggleDesktop = {
        val enabled = viewModel.toggleDesktopMode(state.resolvedTabId)
        state.activeHolder.webView.settings.apply {
            userAgentString = BrowserIdentity.userAgent(context, enabled)
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        state.activeHolder.webView.reload()
        actionScope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(if (enabled) "Sitio de escritorio activado" else "Sitio móvil activado")
        }
        Unit
    }
    val toggleAdBlockSite = if (state.adBlockEnabled && siteHost != null) ({
        val nowPaused = AppSettings.toggleAdBlockPausedSite(siteHost)
        viewModel.clearDetectedVideos(state.resolvedTabId, resetResolved = true)
        state.activeHolder.webView.reload()
        actionScope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(
                if (nowPaused) "AdBlock pausado en $siteHost" else "AdBlock reactivado en $siteHost"
            )
        }
        Unit
    }) else null

    BrowserBottomBar(
        state = BrowserBarState(
            url = state.uiState.currentUrl,
            isLoading = state.uiState.isLoading,
            canGoBack = state.uiState.canGoBack,
            canGoForward = state.uiState.canGoForward,
            isFavorite = state.isFavorite,
            tabCount = state.tabCount,
            desktopMode = state.desktopMode,
            adBlockActive = state.adBlockEnabled,
            adBlockSiteHost = siteHost,
            adBlockPausedOnSite = adBlockPausedHere
        ),
        actions = BrowserBarActions(
            onBack = { state.activeHolder.webView.goBack() },
            onForward = { state.activeHolder.webView.goForward() },
            onRefresh = {
                viewModel.clearDetectedVideos(state.resolvedTabId, resetResolved = true)
                state.activeHolder.webView.reload()
            },
            onStop = { state.activeHolder.webView.stopLoading() },
            onNavigate = { newUrl -> state.activeHolder.webView.loadUrl(newUrl) },
            onHome = onNavigateUp,
            onToggleFavorite = { viewModel.toggleFavorite(state.activeHolder.webView.title ?: "Página web") },
            onOpenTabs = { sheets.showTabs = true },
            onNewTab = { viewModel.openNewTab(AppSettings.searchEngine.value.homeUrl) },
            onSwitchTab = { delta -> viewModel.switchAdjacentTab(delta) },
            onToggleDesktopMode = toggleDesktop,
            onShowRequestLog = if (state.diagnostics) ({ sheets.showRequestLog = true }) else null,
            onToggleAdBlockSite = toggleAdBlockSite
        )
    )
}

@Composable
private fun BrowserWebViewViewport(
    resolvedTabId: String,
    activeRenderGen: Int,
    activeHolder: TabWebViewHolder,
    uiState: BrowserUiState,
    snackbarHostState: SnackbarHostState,
    tourActive: Boolean,
    modifier: Modifier = Modifier
) {
    // La página ocupa todo el alto disponible sin botones flotantes encima; los avisos de video
    // y envío van acoplados arriba de la barra de direcciones.
    Box(modifier = modifier) {
        key(resolvedTabId, activeRenderGen) {
            AndroidView(
                factory = {
                    (activeHolder.webView.parent as? ViewGroup)?.removeView(activeHolder.webView)
                    activeHolder.webView
                },
                modifier = Modifier.fillMaxSize()
            )
        }

        val animatedProgress by animateFloatAsState(
            targetValue = (uiState.loadingProgress / 100f).coerceIn(0f, 1f),
            animationSpec = tween(durationMillis = 160),
            label = "browserProgress"
        )
        if (uiState.isLoading) {
            if (uiState.loadingProgress in 1..99) {
                LinearProgressIndicator(
                    progress = { animatedProgress },
                    modifier = Modifier.fillMaxWidth().height(3.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = Castly.colors.divider,
                    drawStopIndicator = {}
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(3.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = Castly.colors.divider
                )
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            // La tarjeta de la visita va abajo: los avisos pasan arriba para que se lean
            modifier = Modifier.align(if (tourActive) Alignment.TopCenter else Alignment.BottomCenter)
        )
    }
}

@Composable
private fun VideoResolvingDockedBar() {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Column {
            HorizontalDivider(color = Castly.colors.divider)
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CircularProgressIndicator(
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(16.dp),
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = "Buscando el video…",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

/** Barra acoplada encima de la barra URL cuando se detecta al menos un video en la página. */
@Composable
private fun VideoDetectedDockedBar(
    video: VideoUrl,
    videoCount: Int,
    isCasting: Boolean,
    checkingTv: Boolean,
    onOpenVideos: () -> Unit,
    onCastOrQueue: () -> Unit
) {
    val label = if (videoCount > 1) "$videoCount videos" else "Video listo"
    val format = streamBadgeLabel(video)
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Column {
            HorizontalDivider(color = Castly.colors.divider)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClickLabel = "Abrir videos detectados", onClick = onOpenVideos)
                        .padding(horizontal = 4.dp, vertical = 2.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .background(Color(0xFF22C55E), CircleShape)
                        )
                        Text(
                            text = "$label · $format",
                            style = MaterialTheme.typography.labelLarge.tabular(),
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text(
                        text = "Tocá para verlo antes o elegir otro",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                VideoDetectedActionButton(
                    isCasting = isCasting,
                    checkingTv = checkingTv,
                    onClick = onCastOrQueue
                )
            }
        }
    }
}

@Composable
private fun VideoDetectedActionButton(
    isCasting: Boolean,
    checkingTv: Boolean,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        enabled = !checkingTv || isCasting,
        shape = CircleShape,
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
        modifier = Modifier.tourTarget(TourTarget.SEND)
    ) {
        when {
            isCasting -> {
                Icon(Icons.AutoMirrored.Filled.PlaylistAdd, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("A la cola", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
            }
            checkingTv -> {
                CircularProgressIndicator(
                    color = MaterialTheme.colorScheme.onPrimary,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("Buscando…", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
            }
            else -> {
                Icon(Icons.Default.Cast, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Enviar al TV", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
            }
        }
    }
}
