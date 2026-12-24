package com.personal.castly.core.sniffer

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature

/**
 * Configuración común de los WebView que buscan videos: las pestañas del navegador y la página
 * oculta que abre el próximo capítulo. Si difieren, un sitio puede andar en una y no en la otra.
 */
// RestrictedApi: androidx.webkit marca REQUESTED_WITH_HEADER_ALLOW_LIST como interna (la API está
// deprecada), pero sigue siendo la única forma de no mandar X-Requested-With; en WebViews que ya no
// la tienen, isFeatureSupported da false y no se hace nada.
@SuppressLint("SetJavaScriptEnabled", "RestrictedApi")
internal fun WebView.applySnifferSettings(userAgent: String) {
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
        userAgentString = userAgent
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
}

/**
 * pauseTimers() frena el JavaScript de TODOS los WebView de la app. El navegador lo usa al quedar en
 * segundo plano; la página oculta tiene que poder andar igual y dejarlo como estaba al terminar.
 */
internal object WebViewTimers {
    @Volatile var pausedByBrowser = false
}
