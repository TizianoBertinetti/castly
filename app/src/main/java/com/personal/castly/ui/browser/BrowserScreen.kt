package com.personal.castly.ui.browser

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import androidx.core.net.toUri
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RemoveModerator
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.personal.castly.cast.CastManager
import com.personal.castly.core.sniffer.BrowserIdentity
import com.personal.castly.core.sniffer.RequestLog
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoSnifferClient
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.PageRelay
import com.personal.castly.data.favicons.FaviconStore
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.ui.cast.CastDeviceSheet
import com.personal.castly.ui.cast.RemoteControlSheet
import com.personal.castly.ui.components.MiniPlayer
import com.personal.castly.ui.components.REMOTE_PANEL_WIDTH
import com.personal.castly.ui.components.fitsRemotePanel
import com.personal.castly.ui.theme.Castly
import com.personal.castly.ui.theme.tabular
import com.personal.castly.ui.tour.LocalTour
import com.personal.castly.ui.tour.TourTarget
import com.personal.castly.ui.tour.tourTarget
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val MAX_LIVE_WEBVIEWS = 3

/** Elige los IDs de pestañas inactivas más antiguas para mantener acotada la RAM de Chromium. */
internal fun pickTabHoldersToEvict(
    lastUsedByTabId: Map<String, Long>,
    activeTabId: String,
    maxLive: Int = MAX_LIVE_WEBVIEWS
): List<String> {
    if (maxLive < 1 || lastUsedByTabId.size <= maxLive) return emptyList()
    val excess = lastUsedByTabId.size - maxLive
    return lastUsedByTabId.entries
        .asSequence()
        .filter { it.key != activeTabId }
        .sortedWith(compareBy<Map.Entry<String, Long>> { it.value }.thenBy { it.key })
        .take(excess)
        .map { it.key }
        .toList()
}

private class TabWebViewHolder(
    val webView: WebView,
    val client: VideoSnifferClient,
    val destroyedByRenderGone: AtomicBoolean,
    val renderGeneration: Int,
    var paused: Boolean = false,
    var lastUsedAtMs: Long = System.currentTimeMillis()
)

private const val PAUSE_MEDIA_JS = """
(function pauseAll(doc) {
  try {
    if (!doc) return;
    var els = doc.querySelectorAll('video, audio');
    for (var i = 0; i < els.length; i++) {
      try { if (!els[i].paused) els[i].pause(); } catch (e) {}
    }
    var frames = doc.querySelectorAll('iframe');
    for (var j = 0; j < frames.length; j++) {
      try { pauseAll(frames[j].contentDocument); } catch (e) {}
    }
  } catch (e) {}
})(document);
"""

private fun pauseHtmlMedia(webView: WebView) {
    runCatching { webView.evaluateJavascript(PAUSE_MEDIA_JS, null) }
}

private fun disposeTabHolder(holder: TabWebViewHolder) {
    holder.client.uninstallServiceWorkerClient()
    // VideoSnifferClient.onRenderProcessGone ya destruyó este WebView: no destruirlo dos veces
    if (!holder.destroyedByRenderGone.get()) {
        (holder.webView.parent as? ViewGroup)?.removeView(holder.webView)
        holder.webView.stopLoading()
        holder.webView.destroy()
    }
}

// RestrictedApi: androidx.webkit marca REQUESTED_WITH_HEADER_ALLOW_LIST como interna (la API está
// deprecada), pero sigue siendo la única forma de no mandar X-Requested-With; en WebViews que ya no
// la tienen, isFeatureSupported da false y no se hace nada.
@SuppressLint("SetJavaScriptEnabled", "RestrictedApi")
@Composable
fun BrowserScreen(
    initialUrl: String?,
    onNavigateUp: () -> Unit,
    viewModel: BrowserViewModel = viewModel()
) {
    val context = LocalContext.current
    val initialTarget = remember(initialUrl) { initialUrl ?: AppSettings.searchEngine.value.homeUrl }
    val ensuredInitialTabId = remember { viewModel.ensureInitialTab(initialTarget) }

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
    // Android 13+: la notificación del cast (con sus botones) necesita permiso. Se pide al primer envío,
    // que es cuando hace falta (NP-13); si se niega, el cast anda igual.
    var pendingAfterPermission by remember { mutableStateOf<(() -> Unit)?>(null) }
    val notificationPermission = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { pendingAfterPermission?.invoke(); pendingAfterPermission = null }
    fun askNotificationsThen(action: () -> Unit) {
        val needed = android.os.Build.VERSION.SDK_INT >= 33 && androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.POST_NOTIFICATIONS
        ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        if (needed) {
            pendingAfterPermission = action
            notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        } else {
            action()
        }
    }
    val castSession by CastManager.sessionState.collectAsStateWithLifecycle()
    val castFailure by CastManager.failure.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var showCastSheet by remember { mutableStateOf(false) }
    var showDetectedVideosSheet by remember { mutableStateOf(false) }
    var showTabsSheet by remember { mutableStateOf(false) }
    LaunchedEffect(detectedVideos.isEmpty()) {
        if (detectedVideos.isEmpty()) showDetectedVideosSheet = false
    }
    var showChangeTv by remember { mutableStateOf(false) }
    var showRemoteSheet by remember { mutableStateOf(false) }
    LaunchedEffect(castSession.isCasting) {
        if (!castSession.isCasting) showRemoteSheet = false
    }
    LaunchedEffect(castFailure) {
        if (castFailure != null) showRemoteSheet = false
    }
    val tour = LocalTour.current
    DisposableEffect(tour) {
        onDispose { tour.videoFound = false }
    }
    LaunchedEffect(detectedVideo != null) { tour.videoFound = detectedVideo != null }
    var showRequestLog by remember { mutableStateOf(false) }
    val diagnostics by AppSettings.diagnosticsMode.collectAsStateWithLifecycle()
    LaunchedEffect(diagnostics) { RequestLog.enabled = diagnostics }
    val adBlockEnabled by AppSettings.adBlockEnabled.collectAsStateWithLifecycle()
    val adBlockPausedSites by AppSettings.adBlockPausedSites.collectAsStateWithLifecycle()
    val actionScope = rememberCoroutineScope()

    val tabHolders = remember { mutableStateMapOf<String, TabWebViewHolder>() }
    val renderGenerations = remember { mutableStateMapOf<String, Int>() }
    val restoreUrls = remember { mutableStateMapOf<String, String>() }
    var savedActiveUrl by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(uiState.currentUrl) {
        if (uiState.currentUrl.isNotBlank()) savedActiveUrl = uiState.currentUrl
    }

    // Pantalla completa del player de la página (UI-FS)
    var fullscreenView by remember { mutableStateOf<View?>(null) }
    var fullscreenCallback by remember { mutableStateOf<WebChromeClient.CustomViewCallback?>(null) }

    fun createTabHolder(tabId: String, initialDesktop: Boolean, renderGen: Int): TabWebViewHolder {
        val destroyed = AtomicBoolean(false)
        lateinit var client: VideoSnifferClient
        lateinit var holderRef: TabWebViewHolder
        val view = WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                loadWithOverviewMode = true
                useWideViewPort = true
                // S-3: compatibilidad (imágenes y video HTTP sí; scripts HTTP en páginas HTTPS no)
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                mediaPlaybackRequiresUserGesture = false

                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = false

                // Chrome real del celular o escritorio según la pestaña (ver BrowserIdentity)
                userAgentString = BrowserIdentity.userAgent(context, initialDesktop)
            }
            // El WebView manda "X-Requested-With: com.personal.castly" en cada pedido: delata que es
            // una app y varios CDNs de deportes lo usan para bloquear. Se manda a ningún origen.
            if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                @Suppress("DEPRECATION")
                WebSettingsCompat.setRequestedWithHeaderOriginAllowList(settings, emptySet())
            }
            // Los players viven en iframes de otro dominio (a menudo detrás de Cloudflare) y sin
            // cookies de terceros no pasan el desafío anti-bot ni guardan la sesión.
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

            webChromeClient = object : WebChromeClient() {
                override fun onReceivedTitle(view: WebView?, title: String?) {
                    viewModel.onTitleChanged(tabId, title)
                }

                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    viewModel.onProgressChanged(tabId, newProgress)
                }

                override fun onReceivedIcon(view: WebView?, icon: Bitmap?) {
                    FaviconStore.save(view?.url, icon)
                }

                override fun onCreateWindow(
                    view: WebView?, isDialog: Boolean,
                    isUserGesture: Boolean, resultMsg: android.os.Message?
                ): Boolean {
                    // Las ventanas que abre la página solas son popups de publicidad y no se abren. Un link
                    // con target=_blank que tocó el usuario intenta abrir en nueva pestaña (o aquí si está lleno).
                    fun openTargetUrl(targetUrl: String) {
                        val newTabId = viewModel.openNewTab(
                            url = targetUrl,
                            desktopMode = viewModel.isTabDesktopMode(tabId)
                        )
                        if (newTabId == null) {
                            view?.loadUrl(targetUrl)
                        }
                    }
                    val hit = view?.hitTestResult
                    if (isUserGesture && hit != null) {
                        when (hit.type) {
                            WebView.HitTestResult.SRC_ANCHOR_TYPE -> {
                                hit.extra?.takeIf { it.startsWith("http") }?.let(::openTargetUrl)
                            }
                            WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                                val handler = android.os.Handler(android.os.Looper.getMainLooper()) { msg ->
                                    msg.data.getString("url")?.takeIf { it.startsWith("http") }?.let(::openTargetUrl)
                                    true
                                }
                                view.requestFocusNodeHref(handler.obtainMessage())
                            }
                        }
                    }
                    return false
                }

                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    fullscreenCallback?.onCustomViewHidden()
                    if (view == null) {
                        fullscreenView = null
                        fullscreenCallback = null
                        callback?.onCustomViewHidden()
                        return
                    }
                    fullscreenView = view
                    fullscreenCallback = callback
                }

                override fun onHideCustomView() {
                    fullscreenView = null
                    fullscreenCallback = null
                }
            }

            client = VideoSnifferClient(
                onVideoDetected = { videoUrl -> viewModel.onVideoDetected(tabId, videoUrl) },
                onPageStateChanged = { state -> viewModel.onPageStateChanged(tabId, state) },
                onAudioOnly = { url -> viewModel.onAudioOnly(tabId, url) },
                onSubtitleDetected = { track -> viewModel.onSubtitleDetected(tabId, track) },
                onSubtitleDiscarded = { url -> viewModel.onSubtitleDiscarded(tabId, url) },
                onPlaylistParts = { urls -> viewModel.onPlaylistParts(tabId, urls) },
                onUnsupportedPlayer = { viewModel.onUnsupportedPlayer(tabId) },
                onRenderGone = { lastUrl ->
                    destroyed.set(true)
                    if (tabHolders[tabId] === holderRef) tabHolders.remove(tabId)
                    fullscreenView = null
                    fullscreenCallback = null
                    val fallback = lastUrl ?: viewModel.tabs.value.firstOrNull { it.id == tabId }?.url
                    if (!fallback.isNullOrBlank()) restoreUrls[tabId] = fallback
                    renderGenerations[tabId] = renderGen + 1
                }
            )
            webViewClient = client
            addJavascriptInterface(client.AndroidBridge(), "AndroidBridge")
            client.installDocumentStartScripts(this)
        }
        holderRef = TabWebViewHolder(view, client, destroyed, renderGen)
        return holderRef
    }

    val activeTabSummary = tabs.firstOrNull { it.id == resolvedTabId }
    val activeRenderGen = renderGenerations[resolvedTabId] ?: 0
    val activeHolder = remember(resolvedTabId, activeRenderGen) {
        val existing = tabHolders[resolvedTabId]
        if (existing != null && existing.renderGeneration == activeRenderGen) {
            existing
        } else {
            createTabHolder(
                tabId = resolvedTabId,
                initialDesktop = activeTabSummary?.desktopMode ?: viewModel.isTabDesktopMode(resolvedTabId),
                renderGen = activeRenderGen
            ).also { holder ->
                tabHolders[resolvedTabId] = holder
                val target = restoreUrls.remove(resolvedTabId)
                    ?: activeTabSummary?.url?.takeIf { it.isNotBlank() }
                    ?: savedActiveUrl?.takeIf { resolvedTabId == ensuredInitialTabId }
                    ?: initialTarget
                if (holder.webView.url == null) holder.webView.loadUrl(target)
            }
        }
    }

    LaunchedEffect(resolvedTabId, activeHolder) {
        activeHolder.lastUsedAtMs = System.currentTimeMillis()
        if (fullscreenView != null) {
            fullscreenCallback?.onCustomViewHidden()
            fullscreenView = null
            fullscreenCallback = null
        }
        val relayActive = PageRelay.isActive()
        for ((tabId, holder) in tabHolders) {
            if (holder.destroyedByRenderGone.get()) continue
            if (tabId == resolvedTabId) {
                if (holder.paused) {
                    holder.webView.onResume()
                    holder.paused = false
                }
            } else if (!holder.paused && !relayActive) {
                pauseHtmlMedia(holder.webView)
                holder.webView.onPause()
                holder.paused = true
            }
        }
        // Mantiene hasta 3 WebViews vivos para cuidar RAM sin destruir nunca la pestaña de un PageRelay activo.
        if (!relayActive && tabHolders.size > MAX_LIVE_WEBVIEWS) {
            val victims = pickTabHoldersToEvict(
                lastUsedByTabId = tabHolders.mapValues { it.value.lastUsedAtMs },
                activeTabId = resolvedTabId
            )
            val currentTabs = viewModel.tabs.value
            for (victimId in victims) {
                val victim = tabHolders.remove(victimId) ?: continue
                val savedUrl = victim.webView.url
                    ?.takeIf { it.isNotBlank() && it != "about:blank" }
                    ?: currentTabs.firstOrNull { it.id == victimId }?.url
                if (!savedUrl.isNullOrBlank()) restoreUrls[victimId] = savedUrl
                disposeTabHolder(victim)
            }
        }
        activeHolder.client.installServiceWorkerClient()
    }

    LaunchedEffect(castSession.isCasting) {
        if (castSession.isCasting && !PageRelay.isActive()) {
            for (holder in tabHolders.values) {
                if (!holder.destroyedByRenderGone.get()) {
                    pauseHtmlMedia(holder.webView)
                }
            }
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    val currentTabId by rememberUpdatedState(resolvedTabId)
    DisposableEffect(lifecycleOwner) {
        var timersPaused = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    if (!PageRelay.isActive()) {
                        var anyAlive: WebView? = null
                        for (holder in tabHolders.values) {
                            if (holder.destroyedByRenderGone.get()) continue
                            anyAlive = anyAlive ?: holder.webView
                            pauseHtmlMedia(holder.webView)
                            if (!holder.paused) {
                                holder.webView.onPause()
                                holder.paused = true
                            }
                        }
                        anyAlive?.pauseTimers()
                        if (anyAlive != null) timersPaused = true
                    }
                }
                Lifecycle.Event.ON_RESUME -> {
                    if (timersPaused) {
                        val target = tabHolders[currentTabId]?.takeIf { !it.destroyedByRenderGone.get() }
                            ?: tabHolders.values.firstOrNull { !it.destroyedByRenderGone.get() }
                        target?.webView?.resumeTimers()
                        timersPaused = false
                    }
                    tabHolders[currentTabId]?.let { active ->
                        if (!active.destroyedByRenderGone.get() && active.paused) {
                            active.webView.onResume()
                            active.paused = false
                        }
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (timersPaused) {
                tabHolders.values.firstOrNull { !it.destroyedByRenderGone.get() }?.webView?.resumeTimers()
                timersPaused = false
            }
        }
    }

    LaunchedEffect(tabs) {
        val aliveIds = tabs.map { it.id }.toSet()
        if (aliveIds.isNotEmpty()) {
            val staleIds = tabHolders.keys.filter { it !in aliveIds }
            staleIds.forEach { staleId ->
                renderGenerations.remove(staleId)
                restoreUrls.remove(staleId)
                tabHolders.remove(staleId)?.let(::disposeTabHolder)
            }
        }
    }

    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            when (event) {
                is BrowserEvent.ShowError -> launch {
                    snackbarHostState.currentSnackbarData?.dismiss()
                    snackbarHostState.showSnackbar(event.message, withDismissAction = true, duration = SnackbarDuration.Long)
                }
                is BrowserEvent.ChooseTv -> showCastSheet = true
                // Abre directo el control remoto, donde está visible "Cambiar TV" sin quedar tapado por un Snackbar
                is BrowserEvent.SentToLastTv -> showRemoteSheet = true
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

    BackHandler(enabled = uiState.canGoBack && fullscreenView == null) {
        if (activeHolder.webView.canGoBack()) activeHolder.webView.goBack() else onNavigateUp()
    }

    DisposableEffect(Unit) {
        onDispose {
            fullscreenView = null
            fullscreenCallback = null
            tabHolders.values.firstOrNull { !it.destroyedByRenderGone.get() }?.webView?.resumeTimers()
            tabHolders.values.forEach(::disposeTabHolder)
            tabHolders.clear()
        }
    }

    // En una tablet el control remoto queda fijo al lado de la página
    val fitsPanel = fitsRemotePanel()
    LaunchedEffect(castSession.isCasting, fitsPanel) {
        if (castSession.isCasting && fitsPanel && tour.step == null) showRemoteSheet = true
    }
    val remoteDocked = fitsPanel && showRemoteSheet && castSession.isCasting

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .safeDrawingPadding()
            .padding(end = if (remoteDocked) REMOTE_PANEL_WIDTH else 0.dp)
    ) {
        // La página ocupa todo el alto disponible sin botones flotantes encima; los avisos de video
        // y envío van acoplados arriba de la barra de direcciones.
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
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
                modifier = Modifier.align(if (tour.step == null) Alignment.BottomCenter else Alignment.TopCenter)
            )
        }

        AnimatedVisibility(visible = castSession.isCasting && !remoteDocked) {
            MiniPlayer(
                sessionState = castSession,
                onPlayPause = { if (castSession.isPlaying) CastManager.pause() else CastManager.play() },
                onStop = { CastManager.stop() },
                onClick = {
                    tour.onBarTapped()
                    showRemoteSheet = true
                },
                modifier = Modifier.tourTarget(TourTarget.MINI_PLAYER)
            )
        }

        // YouTube & co.: sacar el stream tarda uno o dos segundos
        AnimatedVisibility(
            visible = resolving && detectedVideo == null,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically()
        ) {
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

        AnimatedVisibility(
            visible = detectedVideo != null,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically()
        ) {
            detectedVideo?.let { activeVideo ->
                VideoDetectedDockedBar(
                    video = activeVideo,
                    videoCount = detectedVideos.size,
                    isCasting = castSession.isCasting,
                    checkingTv = checkingTv,
                    onOpenVideos = { showDetectedVideosSheet = true },
                    onCastOrQueue = {
                        if (castSession.isCasting) {
                            viewModel.onAddToQueue(activeHolder.webView.title)
                        } else {
                            askNotificationsThen { viewModel.onCastButton(activeHolder.webView.title) }
                        }
                    }
                )
            }
        }

        val siteHost = remember(uiState.currentUrl) { AppSettings.normalizeSiteHost(uiState.currentUrl) }
        val adBlockPausedHere = remember(siteHost, adBlockPausedSites) {
            AppSettings.isSiteAdBlockPaused(siteHost, adBlockPausedSites)
        }
        val toggleDesktop = {
            val enabled = viewModel.toggleDesktopMode(resolvedTabId)
            activeHolder.webView.settings.apply {
                userAgentString = BrowserIdentity.userAgent(context, enabled)
                useWideViewPort = true
                loadWithOverviewMode = true
            }
            activeHolder.webView.reload()
            actionScope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                snackbarHostState.showSnackbar(if (enabled) "Sitio de escritorio activado" else "Sitio móvil activado")
            }
            Unit
        }
        val toggleAdBlockSite = if (adBlockEnabled && siteHost != null) ({
            val nowPaused = AppSettings.toggleAdBlockPausedSite(siteHost)
            viewModel.clearDetectedVideos(resolvedTabId, resetResolved = true)
            activeHolder.webView.reload()
            actionScope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                snackbarHostState.showSnackbar(
                    if (nowPaused) "AdBlock pausado en $siteHost" else "AdBlock reactivado en $siteHost"
                )
            }
            Unit
        }) else null

        BrowserBottomBar(
            url = uiState.currentUrl,
            isLoading = uiState.isLoading,
            canGoBack = uiState.canGoBack,
            canGoForward = uiState.canGoForward,
            isFavorite = isFavorite,
            tabCount = tabs.size.coerceAtLeast(1),
            desktopMode = desktopMode,
            onBack = { activeHolder.webView.goBack() },
            onForward = { activeHolder.webView.goForward() },
            onRefresh = {
                viewModel.clearDetectedVideos(resolvedTabId, resetResolved = true)
                activeHolder.webView.reload()
            },
            onStop = { activeHolder.webView.stopLoading() },
            onNavigate = { newUrl -> activeHolder.webView.loadUrl(newUrl) },
            onHome = onNavigateUp,
            onToggleFavorite = { viewModel.toggleFavorite(activeHolder.webView.title ?: "Página web") },
            onOpenTabs = { showTabsSheet = true },
            onNewTab = { viewModel.openNewTab(AppSettings.searchEngine.value.homeUrl) },
            onSwitchTab = { delta -> viewModel.switchAdjacentTab(delta) },
            onToggleDesktopMode = toggleDesktop,
            onShowRequestLog = if (diagnostics) ({ showRequestLog = true }) else null,
            adBlockActive = adBlockEnabled,
            adBlockSiteHost = siteHost,
            adBlockPausedOnSite = adBlockPausedHere,
            onToggleAdBlockSite = toggleAdBlockSite
        )
    }

    if (showTabsSheet) {
        BrowserTabsSheet(
            tabs = tabs,
            onSelectTab = { id ->
                viewModel.selectTab(id)
                showTabsSheet = false
            },
            onCloseTab = { id ->
                val closedLast = viewModel.closeTab(id)
                if (closedLast) {
                    showTabsSheet = false
                    onNavigateUp()
                }
            },
            onNewTab = {
                viewModel.openNewTab(AppSettings.searchEngine.value.homeUrl)
                showTabsSheet = false
            },
            onDismiss = { showTabsSheet = false }
        )
    }

    if (showCastSheet) {
        val enrichedVideo = viewModel.videoToCast(activeHolder.webView.title, detectedVideo)
        CastDeviceSheet(
            videoUrl = enrichedVideo,
            pageTitle = activeHolder.webView.title,
            onDeviceSelected = { deviceId, choice ->
                val started = viewModel.onCastDeviceSelected(deviceId, activeHolder.webView.title, choice)
                showCastSheet = false
                showRemoteSheet = started != null
            },
            onDismiss = { showCastSheet = false },
            detectedVideos = detectedVideos,
            onSelectVideo = { viewModel.selectDetectedVideo(it.url) }
        )
    }

    if (showDetectedVideosSheet && detectedVideos.isNotEmpty()) {
        DetectedVideosSheet(
            videos = detectedVideos,
            selectedUrl = detectedVideo?.url,
            isCasting = castSession.isCasting,
            onSelectAndAct = { picked ->
                viewModel.selectDetectedVideo(picked.url)
                showDetectedVideosSheet = false
                askNotificationsThen { viewModel.onCastButton(activeHolder.webView.title) }
            },
            onDismiss = { showDetectedVideosSheet = false },
            onAddToQueue = { picked ->
                viewModel.onAddToQueue(activeHolder.webView.title, baseVideo = picked, tabId = resolvedTabId)
            },
            onRemoveVideo = { picked -> viewModel.removeDetectedVideo(picked.url, resolvedTabId) },
            onClearAll = {
                viewModel.clearDetectedVideos(resolvedTabId)
                showDetectedVideosSheet = false
            },
            onOpenExternal = { picked ->
                val mime = when (picked.type) {
                    StreamType.HLS -> "application/x-mpegURL"
                    StreamType.DASH -> "application/dash+xml"
                    StreamType.MP4 -> "video/mp4"
                    else -> "video/*"
                }
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(picked.url.toUri(), mime)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try {
                    context.startActivity(intent)
                } catch (_: ActivityNotFoundException) {
                    actionScope.launch {
                        snackbarHostState.currentSnackbarData?.dismiss()
                        snackbarHostState.showSnackbar("No hay un reproductor externo instalado (como VLC)")
                    }
                }
            },
            onCopyUrl = { picked ->
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Enlace de video", picked.url))
                actionScope.launch {
                    snackbarHostState.currentSnackbarData?.dismiss()
                    snackbarHostState.showSnackbar("Enlace copiado")
                }
            },
            onProbeVideo = { picked -> withContext(Dispatchers.IO) { CastManager.probeStreamSummary(picked) } }
        )
    }

    if (showChangeTv) {
        CastDeviceSheet(
            title = "Cambiar TV",
            videoUrl = CastManager.currentCastVideo(),
            pageTitle = castSession.videoTitle,
            onDeviceSelected = { deviceId, choice ->
                val device = CastManager.getDevice(deviceId)
                val video = CastManager.currentCastVideo()
                if (device != null && video != null) {
                    CastManager.startCast(device, video, choice)
                }
                showChangeTv = false
                showRemoteSheet = device != null && video != null
            },
            onDismiss = { showChangeTv = false }
        )
    }

    if (showRequestLog) {
        RequestLogSheet(pageUrl = activeHolder.webView.url, onDismiss = { showRequestLog = false })
    }

    // Si el cast falla o termina, no queda nada que controlar (como en MainScreen)
    if (showRemoteSheet && castSession.isCasting) {
        val remote = @Composable {
            RemoteControlSheet(
                sessionState = castSession,
                onDismiss = { showRemoteSheet = false },
                onChangeTv = {
                    if (!remoteDocked) showRemoteSheet = false
                    showChangeTv = true
                },
                docked = remoteDocked
            )
        }
        if (remoteDocked) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterEnd) { remote() } else remote()
    }

    // El video de la página en pantalla completa, por encima de todo; Atrás vuelve a la página
    fullscreenView?.let { view ->
        BackHandler {
            val cb = fullscreenCallback
            fullscreenView = null
            fullscreenCallback = null
            cb?.onCustomViewHidden()
        }
        Box(modifier = Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black)) {
            key(view) {
                AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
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
    val format = streamBadgeLabel(video.type)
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

                Button(
                    onClick = onCastOrQueue,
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
        }
    }
}

/** Barra del navegador: hasta 4 botones en reposo; al enfocar la dirección se expande a todo el ancho. */
@Composable
private fun BrowserBottomBar(
    url: String,
    isLoading: Boolean,
    canGoBack: Boolean,
    canGoForward: Boolean,
    isFavorite: Boolean,
    tabCount: Int,
    desktopMode: Boolean,
    onBack: () -> Unit,
    onForward: () -> Unit,
    onRefresh: () -> Unit,
    onStop: () -> Unit,
    onNavigate: (String) -> Unit,
    onHome: () -> Unit,
    onToggleFavorite: () -> Unit,
    onOpenTabs: () -> Unit,
    onNewTab: () -> Unit,
    onSwitchTab: (Int) -> Unit,
    onToggleDesktopMode: () -> Unit,
    onShowRequestLog: (() -> Unit)?,
    adBlockActive: Boolean = false,
    adBlockSiteHost: String? = null,
    adBlockPausedOnSite: Boolean = false,
    onToggleAdBlockSite: (() -> Unit)? = null
) {
    val displayUrl = remember(url) {
        url.removePrefix("https://").removePrefix("http://").removePrefix("www.")
    }
    var isEditingUrl by remember { mutableStateOf(false) }
    var fieldValue by remember { mutableStateOf(TextFieldValue(displayUrl)) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    val haptics = LocalHapticFeedback.current
    val isHttps = url.startsWith("https://", ignoreCase = true)

    // Solo sincroniza desde el navegador cuando el usuario no está escribiendo
    LaunchedEffect(displayUrl, isEditingUrl) {
        if (!isEditingUrl) {
            fieldValue = TextFieldValue(displayUrl, TextRange(displayUrl.length))
        }
    }

    BackHandler(enabled = isEditingUrl) {
        isEditingUrl = false
        focusManager.clearFocus()
    }

    fun submitUrl() {
        val typed = fieldValue.text
        isEditingUrl = false
        focusManager.clearFocus()
        AppSettings.resolveInput(typed)?.let(onNavigate)
    }

    val hasActiveStatusBadges = !isEditingUrl && (desktopMode || (adBlockActive && adBlockPausedOnSite && onToggleAdBlockSite != null))

    Column {
        HorizontalDivider(thickness = 1.dp, color = Castly.colors.divider)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Castly.colors.bar)
                .padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (!isEditingUrl) {
                IconButton(onClick = onHome, modifier = Modifier.tourTarget(TourTarget.HOME_BUTTON)) {
                    Icon(Icons.Default.Home, contentDescription = "Inicio", tint = MaterialTheme.colorScheme.onSurface)
                }
                IconButton(onClick = onBack, enabled = canGoBack) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Atrás",
                        tint = if (canGoBack) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f)
                    )
                }
            }

            Row(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 4.dp)
                    .clip(CircleShape)
                    .background(Castly.colors.field)
                    .then(
                        if (!isEditingUrl && tabCount > 1) {
                            Modifier.pointerInput(tabCount) {
                                var totalDrag = 0f
                                detectHorizontalDragGestures(
                                    onDragStart = { totalDrag = 0f },
                                    onHorizontalDrag = { _, dragAmount -> totalDrag += dragAmount },
                                    onDragEnd = {
                                        if (abs(totalDrag) > 64f) {
                                            val dir = if (totalDrag > 0f) -1 else 1
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            onSwitchTab(dir)
                                        }
                                    }
                                )
                            }
                        } else {
                            Modifier
                        }
                    )
                    .padding(
                        start = 12.dp,
                        end = if (isEditingUrl) 4.dp else if (hasActiveStatusBadges) 6.dp else 12.dp,
                        top = if (isEditingUrl) 4.dp else if (hasActiveStatusBadges) 6.dp else 10.dp,
                        bottom = if (isEditingUrl) 4.dp else if (hasActiveStatusBadges) 6.dp else 10.dp
                    ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (!isEditingUrl && isHttps) {
                    Icon(
                        Icons.Default.Lock,
                        contentDescription = "Conexión segura HTTPS",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                }
                BasicTextField(
                    value = fieldValue,
                    onValueChange = { fieldValue = it },
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        imeAction = ImeAction.Go,
                        keyboardType = KeyboardType.Uri
                    ),
                    keyboardActions = KeyboardActions(onGo = { submitUrl() }),
                    modifier = Modifier
                        .weight(1f)
                        .onFocusChanged { focus ->
                            if (focus.isFocused && !isEditingUrl) {
                                isEditingUrl = true
                                val editable = url.takeIf { it.isNotBlank() } ?: displayUrl
                                fieldValue = TextFieldValue(editable, TextRange(0, editable.length))
                            } else if (!focus.isFocused && isEditingUrl) {
                                isEditingUrl = false
                            }
                        }
                )
                if (isEditingUrl) {
                    if (fieldValue.text.isNotEmpty()) {
                        IconButton(
                            onClick = { fieldValue = TextFieldValue("") },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(Icons.Default.Close, contentDescription = "Borrar dirección", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                        }
                    }
                    IconButton(
                        onClick = { submitUrl() },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = "Ir", tint = Castly.colors.accentText, modifier = Modifier.size(20.dp))
                    }
                } else {
                    if (desktopMode) {
                        Spacer(modifier = Modifier.width(4.dp))
                        Surface(
                            onClick = onToggleDesktopMode,
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier
                                .size(26.dp)
                                .semantics { contentDescription = "Sitio de escritorio activo, tocar para volver a móvil" }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.Default.DesktopWindows, contentDescription = null, modifier = Modifier.size(14.dp))
                            }
                        }
                    }
                    if (adBlockActive && adBlockPausedOnSite && onToggleAdBlockSite != null) {
                        Spacer(modifier = Modifier.width(4.dp))
                        Surface(
                            onClick = onToggleAdBlockSite,
                            shape = CircleShape,
                            color = Color(0x2AF59E0B),
                            contentColor = Color(0xFFF59E0B),
                            modifier = Modifier
                                .size(26.dp)
                                .semantics { contentDescription = "AdBlock pausado en este sitio, tocar para reactivar" }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.Default.RemoveModerator, contentDescription = null, modifier = Modifier.size(14.dp))
                            }
                        }
                    }
                }
            }

            if (!isEditingUrl) {
                IconButton(
                    onClick = onOpenTabs,
                    modifier = Modifier.semantics(mergeDescendants = true) {
                        contentDescription = "Pestañas abiertas ($tabCount)"
                    }
                ) {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .border(1.8.dp, MaterialTheme.colorScheme.onSurface, RoundedCornerShape(5.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = tabCount.toString(),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                            lineHeight = 11.sp
                        )
                    }
                }
                Box {
                    IconButton(onClick = { showOverflowMenu = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = "Más opciones", tint = MaterialTheme.colorScheme.onSurface)
                    }
                    DropdownMenu(expanded = showOverflowMenu, onDismissRequest = { showOverflowMenu = false }) {
                        DropdownMenuItem(
                            text = { Text(if (isFavorite) "Sacar de mis sitios" else "Guardar en mis sitios") },
                            leadingIcon = {
                                Icon(
                                    imageVector = if (isFavorite) Icons.Default.Star else Icons.Default.StarBorder,
                                    contentDescription = null,
                                    tint = if (isFavorite) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            },
                            onClick = { showOverflowMenu = false; onToggleFavorite() }
                        )
                        if (canGoForward) {
                            DropdownMenuItem(
                                text = { Text("Adelante") },
                                leadingIcon = { Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null) },
                                onClick = { showOverflowMenu = false; onForward() }
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(if (isLoading) "Detener carga" else "Recargar") },
                            leadingIcon = { Icon(if (isLoading) Icons.Default.Close else Icons.Default.Refresh, contentDescription = null) },
                            onClick = { showOverflowMenu = false; if (isLoading) onStop() else onRefresh() }
                        )
                        DropdownMenuItem(
                            text = { Text("Nueva pestaña") },
                            leadingIcon = { Icon(Icons.Default.Add, contentDescription = null) },
                            onClick = { showOverflowMenu = false; onNewTab() }
                        )
                        DropdownMenuItem(
                            text = { Text(if (desktopMode) "Cambiar a sitio móvil" else "Sitio de escritorio") },
                            leadingIcon = {
                                Icon(
                                    imageVector = if (desktopMode) Icons.Default.PhoneAndroid else Icons.Default.DesktopWindows,
                                    contentDescription = null
                                )
                            },
                            onClick = { showOverflowMenu = false; onToggleDesktopMode() }
                        )
                        if (adBlockActive && adBlockSiteHost != null && onToggleAdBlockSite != null) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        if (adBlockPausedOnSite) "Reactivar AdBlock en $adBlockSiteHost"
                                        else "Pausar AdBlock en $adBlockSiteHost"
                                    )
                                },
                                leadingIcon = { Icon(Icons.Default.Shield, contentDescription = null) },
                                onClick = { showOverflowMenu = false; onToggleAdBlockSite() }
                            )
                        }
                        if (onShowRequestLog != null) {
                            DropdownMenuItem(
                                text = { Text("Pedidos de la página") },
                                leadingIcon = { Icon(Icons.Default.BugReport, contentDescription = null) },
                                onClick = { showOverflowMenu = false; onShowRequestLog() }
                            )
                        }
                    }
                }
            }
        }
    }
}
