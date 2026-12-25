package com.personal.castly.ui.browser

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.personal.castly.core.episodes.PageLinks
import com.personal.castly.core.sniffer.BrowserIdentity
import com.personal.castly.core.sniffer.PageState
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.SubtitleTrack
import com.personal.castly.core.sniffer.VideoSnifferClient
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.sniffer.WebViewTimers
import com.personal.castly.core.sniffer.applySnifferSettings
import com.personal.castly.data.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * Abre la página del próximo capítulo en un WebView que no se ve ni se escucha, espera a que aparezca
 * el video (igual que en el navegador) y lo devuelve listo para mandar. Anda con la app en segundo
 * plano: el servicio de casteo mantiene vivo el proceso.
 */
internal object EpisodePageLoader {

    private const val TAG = "EpisodePageLoader"
    private const val TIMEOUT_MS = 45_000L
    private const val STEP_MS = 500L
    private const val JS_TIMEOUT_MS = 3_000L
    /** Desde que aparece el primer video: puede ser un anuncio o una variante, y el bueno llega después. */
    private const val SETTLE_ADAPTIVE_MS = 2_500L
    private const val SETTLE_FILE_MS = 6_000L
    /** Muchos players no cargan nada hasta que se los toca. */
    private val TAP_AT_MS = listOf(5_000L, 10_000L, 16_000L, 24_000L)
    private const val WIDTH = 1080
    private const val HEIGHT = 1920

    suspend fun load(context: Context, pending: VideoUrl): VideoUrl? = withContext(Dispatchers.Main) {
        try {
            open(context.applicationContext, pending)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Sin WebView en el sistema, o actualizándose justo ahora
            Log.w(TAG, "No se pudo abrir el próximo episodio: ${e.message}")
            null
        }
    }

    private suspend fun open(context: Context, pending: VideoUrl): VideoUrl? {
        val catalog = DetectedVideoCatalog()
        val subtitles = ConcurrentHashMap<String, SubtitleTrack>()
        var renderGone = false
        var loaded = false
        val site = AppSettings.normalizeSiteHost(pending.url)

        val client = object : VideoSnifferClient(
            onVideoDetected = { video -> catalog.onDetected(video, System.currentTimeMillis()) },
            onPageStateChanged = { state -> if (state is PageState.Finished) loaded = true },
            onAudioOnly = { url -> catalog.remove(url) },
            onSubtitleDetected = { track ->
                if (subtitles.size < MAX_SUBTITLES || subtitles.containsKey(track.url)) {
                    subtitles.merge(track.url, track) { old, new -> if (new.language != null) new else old }
                }
            },
            onRenderGone = { renderGone = true }
        ) {
            /** El toque en el player puede disparar publicidad: una vez cargada, la página no se va a otro sitio. */
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                (loaded && request.isForMainFrame && AppSettings.normalizeSiteHost(request.url.toString()) != site) ||
                    super.shouldOverrideUrlLoading(view, request)
        }

        val userAgent = pending.headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
            ?: BrowserIdentity.userAgent(context)
        val webView = WebView(context)
        try {
            webView.applySnifferSettings(userAgent)
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) WebViewCompat.setAudioMuted(webView, true)
            webView.webChromeClient = SilentChromeClient
            webView.webViewClient = client
            webView.addJavascriptInterface(client.AndroidBridge(), "AndroidBridge")
            client.installDocumentStartScripts(webView)
            // Sin tamaño, los players que cargan "cuando se ven" no cargan nunca
            webView.measure(
                View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY)
            )
            webView.layout(0, 0, WIDTH, HEIGHT)
            webView.loadUrl(pending.url)

            val started = SystemClock.elapsedRealtime()
            val taps = TAP_AT_MS.toMutableList()
            var firstSeenAt = 0L
            while (!renderGone) {
                webView.resumeTimers() // el navegador los frena al pasar a segundo plano, aun en el medio de esto
                delay(STEP_MS)
                if (renderGone) return null
                val elapsed = SystemClock.elapsedRealtime() - started
                val best = catalog.videos.firstOrNull { it.type != StreamType.WEBSOCKET && it.type != StreamType.UNKNOWN }
                if (best == null) firstSeenAt = 0L // el que había se descartó (era solo audio): la espera empieza de nuevo
                if (best != null) {
                    if (firstSeenAt == 0L) firstSeenAt = elapsed
                    val settle = if (best.type == StreamType.MP4) SETTLE_FILE_MS else SETTLE_ADAPTIVE_MS
                    if (elapsed - firstSeenAt >= settle) return describe(webView, best, pending, userAgent, subtitles)
                } else if (elapsed >= TIMEOUT_MS) {
                    Log.w(TAG, "En ${TIMEOUT_MS / 1000} s no apareció ningún video en ${pending.url}")
                    return null
                } else if (loaded && taps.isNotEmpty() && elapsed >= taps.first()) {
                    taps.removeAt(0)
                    tapPlayer(webView)
                }
            }
            return null
        } finally {
            if (!renderGone) {
                webView.stopLoading()
                if (WebViewTimers.pausedByBrowser) webView.pauseTimers()
                webView.destroy()
            }
        }
    }

    private suspend fun describe(
        webView: WebView,
        video: VideoUrl,
        pending: VideoUrl,
        userAgent: String,
        subtitles: Map<String, SubtitleTrack>
    ): VideoUrl {
        val page = webView.url?.takeIf { it.startsWith("http") } ?: pending.url
        val hasUserAgent = video.headers.keys.any { it.equals("User-Agent", ignoreCase = true) }
        return video.copy(
            headers = if (hasUserAgent) video.headers else video.headers + ("User-Agent" to userAgent),
            title = webView.title?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("http") },
            pageUrl = page,
            subtitles = (video.subtitles + subtitles.values).distinctBy { it.url },
            nextPage = PageLinks.nextEpisode(webView)
        )
    }

    /** Toca el centro del player más grande de la página, como haría el usuario para darle play. */
    private suspend fun tapPlayer(webView: WebView) {
        // Si la página se cuelga o se cae, el WebView no contesta nunca
        val json = withTimeoutOrNull(JS_TIMEOUT_MS) {
            suspendCancellableCoroutine<String?> { cont ->
                webView.evaluateJavascript(PLAYER_CENTER_JS) { if (cont.isActive) cont.resume(it) }
            }
        } ?: return
        val center = runCatching { JSONArray(json) }.getOrNull() ?: return
        val x = (center.optDouble(0, 0.5) * WIDTH).toFloat()
        val y = (center.optDouble(1, 0.5) * HEIGHT).toFloat()
        val now = SystemClock.uptimeMillis()
        for ((action, at) in listOf(MotionEvent.ACTION_DOWN to now, MotionEvent.ACTION_UP to now + 60)) {
            val event = MotionEvent.obtain(now, at, action, x, y, 0)
            webView.dispatchTouchEvent(event)
            event.recycle()
        }
    }

    /** No abre ventanas ni diálogos: no hay nadie mirando para cerrarlos. */
    private object SilentChromeClient : WebChromeClient() {
        override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult): Boolean = dismiss(result)
        override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult): Boolean = dismiss(result)
        override fun onJsBeforeUnload(view: WebView?, url: String?, message: String?, result: JsResult): Boolean = dismiss(result)
        private fun dismiss(result: JsResult): Boolean { result.cancel(); return true }
    }

    private const val MAX_SUBTITLES = 12

    private const val PLAYER_CENTER_JS = """
(function () {
  function biggest(selector) {
    var best = null, area = 0;
    document.querySelectorAll(selector).forEach(function (e) {
      var r = e.getBoundingClientRect(), a = r.width * r.height;
      if (r.width > 150 && r.height > 80 && a > area) { area = a; best = e; }
    });
    return best;
  }
  var e = biggest('video, iframe') || biggest('[class*="player"], [id*="player"]');
  if (!e) return null;
  e.scrollIntoView({ block: 'center' });
  var r = e.getBoundingClientRect();
  return [(r.left + r.width / 2) / innerWidth, (r.top + r.height / 2) / innerHeight];
})();
"""
}
