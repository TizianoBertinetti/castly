package com.personal.castly.ui.browser

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.personal.castly.core.episodes.PageLinks
import com.personal.castly.core.sniffer.BrowserIdentity
import com.personal.castly.core.sniffer.VideoSnifferClient
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.sniffer.WebViewTimers
import com.personal.castly.core.sniffer.applySnifferSettings
import com.personal.castly.core.stream.PageRelay
import com.personal.castly.data.favicons.FaviconStore
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay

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

internal class TabWebViewHolder(
    val webView: WebView,
    val client: VideoSnifferClient,
    val destroyedByRenderGone: AtomicBoolean,
    val renderGeneration: Int,
    var paused: Boolean = false,
    var lastUsedAtMs: Long = System.currentTimeMillis()
)

internal data class TabWebViewConfig(
    val tabId: String,
    val initialDesktop: Boolean,
    val renderGen: Int
)

internal data class TabWebViewCallbacks(
    val onShowFullscreen: (View?, WebChromeClient.CustomViewCallback?) -> Unit,
    val onHideFullscreen: () -> Unit,
    val onRenderGone: (String, TabWebViewHolder, String?) -> Unit
)

internal data class TabPoolState(
    val tabHolders: MutableMap<String, TabWebViewHolder>,
    val renderGenerations: MutableMap<String, Int>,
    val restoreUrls: MutableMap<String, String>
)

internal data class ActiveTabContext(
    val resolvedTabId: String,
    val activeHolder: TabWebViewHolder,
    val tabs: List<BrowserTabSummary>,
    val uiState: BrowserUiState,
    val detectedVideo: VideoUrl?,
    val isCasting: Boolean
)

private val NEXT_EPISODE_SCAN_DELAYS_MS = listOf(300L, 2_000L, 5_000L, 10_000L)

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

internal fun pauseHtmlMedia(webView: WebView) {
    runCatching { webView.evaluateJavascript(PAUSE_MEDIA_JS, null) }
}

internal fun disposeTabHolder(holder: TabWebViewHolder) {
    holder.client.uninstallServiceWorkerClient()
    // VideoSnifferClient.onRenderProcessGone ya destruyó este WebView: no destruirlo dos veces
    if (!holder.destroyedByRenderGone.get()) {
        (holder.webView.parent as? ViewGroup)?.removeView(holder.webView)
        holder.webView.stopLoading()
        holder.webView.destroy()
    }
}

/** La pausa vale para todos los WebView: si Android cerró los que había, la levanta uno pasajero. */
internal fun resumeTimers(context: Context, alive: WebView?) {
    if (alive != null) {
        alive.resumeTimers()
    } else {
        WebView(context).apply {
            resumeTimers()
            destroy()
        }
    }
}

@Composable
internal fun rememberActiveTabHolder(
    resolvedTabId: String,
    tabs: List<BrowserTabSummary>,
    initialTarget: String,
    pool: TabPoolState,
    viewModel: BrowserViewModel,
    callbacks: TabWebViewCallbacks
): Pair<TabWebViewHolder, Int> {
    val context = LocalContext.current
    val activeTabSummary = tabs.firstOrNull { it.id == resolvedTabId }
    val activeRenderGen = pool.renderGenerations[resolvedTabId] ?: 0
    val activeHolder = remember(resolvedTabId, activeRenderGen) {
        val existing = pool.tabHolders[resolvedTabId]
        if (existing != null && existing.renderGeneration == activeRenderGen) {
            existing
        } else {
            val config = TabWebViewConfig(
                tabId = resolvedTabId,
                initialDesktop = activeTabSummary?.desktopMode ?: viewModel.isTabDesktopMode(resolvedTabId),
                renderGen = activeRenderGen
            )
            createTabWebViewHolder(context, config, viewModel, callbacks).also { holder ->
                pool.tabHolders[resolvedTabId] = holder
                val target = pool.restoreUrls.remove(resolvedTabId)
                    ?: activeTabSummary?.url?.takeIf { it.isNotBlank() }
                    ?: initialTarget
                if (holder.webView.url == null) holder.webView.loadUrl(target)
            }
        }
    }
    return activeHolder to activeRenderGen
}

internal fun createTabWebViewHolder(
    context: Context,
    config: TabWebViewConfig,
    viewModel: BrowserViewModel,
    callbacks: TabWebViewCallbacks
): TabWebViewHolder {
    val destroyed = AtomicBoolean(false)
    lateinit var client: VideoSnifferClient
    lateinit var holderRef: TabWebViewHolder
    val view = WebView(context).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )

        // Chrome real del celular o escritorio según la pestaña (ver BrowserIdentity)
        applySnifferSettings(BrowserIdentity.userAgent(context, config.initialDesktop))
        webChromeClient = createTabWebChromeClient(
            tabId = config.tabId,
            viewModel = viewModel,
            onShowFullscreen = callbacks.onShowFullscreen,
            onHideFullscreen = callbacks.onHideFullscreen
        )
        client = VideoSnifferClient(
            onVideoDetected = { videoUrl -> viewModel.onVideoDetected(config.tabId, videoUrl) },
            onPageStateChanged = { state -> viewModel.onPageStateChanged(config.tabId, state) },
            onAudioOnly = { url -> viewModel.onAudioOnly(config.tabId, url) },
            onSubtitleDetected = { track -> viewModel.onSubtitleDetected(config.tabId, track) },
            onSubtitleDiscarded = { url -> viewModel.onSubtitleDiscarded(config.tabId, url) },
            onPlaylistParts = { urls -> viewModel.onPlaylistParts(config.tabId, urls) },
            onUnsupportedPlayer = { viewModel.onUnsupportedPlayer(config.tabId) },
            onRenderGone = { lastUrl ->
                destroyed.set(true)
                callbacks.onRenderGone(config.tabId, holderRef, lastUrl)
            }
        )
        webViewClient = client
        addJavascriptInterface(client.AndroidBridge(), "AndroidBridge")
        client.installDocumentStartScripts(this)
    }
    holderRef = TabWebViewHolder(view, client, destroyed, config.renderGen)
    return holderRef
}

private fun createTabWebChromeClient(
    tabId: String,
    viewModel: BrowserViewModel,
    onShowFullscreen: (View?, WebChromeClient.CustomViewCallback?) -> Unit,
    onHideFullscreen: () -> Unit
): WebChromeClient = object : WebChromeClient() {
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
        isUserGesture: Boolean, resultMsg: Message?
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
                    val handler = Handler(Looper.getMainLooper()) { msg ->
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
        onShowFullscreen(view, callback)
    }

    override fun onHideCustomView() {
        onHideFullscreen()
    }
}

@Composable
internal fun BrowserTabEffects(
    pool: TabPoolState,
    active: ActiveTabContext,
    viewModel: BrowserViewModel,
    onClearFullscreen: () -> Unit,
    onResetFullscreenRefs: () -> Unit
) {
    LaunchedEffect(active.resolvedTabId, active.activeHolder) {
        active.activeHolder.lastUsedAtMs = System.currentTimeMillis()
        onClearFullscreen()
        syncActiveTabAndEvict(pool, active.resolvedTabId, viewModel)
        active.activeHolder.client.installServiceWorkerClient()
    }

    // Próximo capítulo: los links pueden aparecer bastante después que el video
    LaunchedEffect(active.activeHolder, active.uiState.currentUrl, active.uiState.isLoading, active.detectedVideo != null) {
        if (active.detectedVideo == null) return@LaunchedEffect
        for (waitMs in NEXT_EPISODE_SCAN_DELAYS_MS) {
            delay(waitMs)
            if (active.activeHolder.destroyedByRenderGone.get()) return@LaunchedEffect
            val page = active.activeHolder.webView.url ?: continue
            val next = PageLinks.nextEpisode(active.activeHolder.webView) ?: continue
            viewModel.onNextEpisodeFound(active.resolvedTabId, page, next)
            return@LaunchedEffect
        }
    }

    LaunchedEffect(active.isCasting) {
        if (active.isCasting && !PageRelay.isActive()) {
            for (holder in pool.tabHolders.values) {
                if (!holder.destroyedByRenderGone.get()) {
                    pauseHtmlMedia(holder.webView)
                }
            }
        }
    }

    BrowserWebViewLifecycleEffect(
        tabHolders = pool.tabHolders,
        resolvedTabId = active.resolvedTabId
    )

    LaunchedEffect(active.tabs) {
        val aliveIds = active.tabs.map { it.id }.toSet()
        if (aliveIds.isNotEmpty()) {
            val staleIds = pool.tabHolders.keys.filter { it !in aliveIds }
            staleIds.forEach { staleId ->
                pool.renderGenerations.remove(staleId)
                pool.restoreUrls.remove(staleId)
                pool.tabHolders.remove(staleId)?.let(::disposeTabHolder)
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            onResetFullscreenRefs()
            pool.tabHolders.values.firstOrNull { !it.destroyedByRenderGone.get() }?.webView?.resumeTimers()
            pool.tabHolders.values.forEach(::disposeTabHolder)
            pool.tabHolders.clear()
        }
    }
}

private fun syncActiveTabAndEvict(
    pool: TabPoolState,
    resolvedTabId: String,
    viewModel: BrowserViewModel
) {
    val relayActive = PageRelay.isActive()
    for ((tabId, holder) in pool.tabHolders) {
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
    if (!relayActive && pool.tabHolders.size > MAX_LIVE_WEBVIEWS) {
        val victims = pickTabHoldersToEvict(
            lastUsedByTabId = pool.tabHolders.mapValues { it.value.lastUsedAtMs },
            activeTabId = resolvedTabId
        )
        val currentTabs = viewModel.tabs.value
        for (victimId in victims) {
            val victim = pool.tabHolders.remove(victimId) ?: continue
            val savedUrl = victim.webView.url
                ?.takeIf { it.isNotBlank() && it != "about:blank" }
                ?: currentTabs.firstOrNull { it.id == victimId }?.url
            if (!savedUrl.isNullOrBlank()) pool.restoreUrls[victimId] = savedUrl
            disposeTabHolder(victim)
        }
    }
}

@Composable
private fun BrowserWebViewLifecycleEffect(
    tabHolders: Map<String, TabWebViewHolder>,
    resolvedTabId: String
) {
    val context = LocalContext.current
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
                        if (anyAlive != null) {
                            timersPaused = true
                            WebViewTimers.pausedByBrowser = true
                        }
                    }
                }
                Lifecycle.Event.ON_RESUME -> {
                    if (timersPaused) {
                        val target = tabHolders[currentTabId]?.takeIf { !it.destroyedByRenderGone.get() }
                            ?: tabHolders.values.firstOrNull { !it.destroyedByRenderGone.get() }
                        resumeTimers(context, target?.webView)
                        timersPaused = false
                        WebViewTimers.pausedByBrowser = false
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
                resumeTimers(context, tabHolders.values.firstOrNull { !it.destroyedByRenderGone.get() }?.webView)
                timersPaused = false
                WebViewTimers.pausedByBrowser = false
            }
        }
    }
}
