package com.personal.castly.core.sniffer

import android.content.Context
import android.webkit.WebSettings

/**
 * Cómo se presenta el navegador ante los sitios. Se usa el mismo User-Agent en el WebView y en
 * los pedidos que Castly hace por su cuenta al CDN (playlist y segmentos): muchos tokens de
 * streams en vivo quedan atados al navegador que los pidió.
 */
object BrowserIdentity {

    @Volatile
    private var cached: String? = null

    /**
     * El User-Agent real del WebView (versión de Chrome y modelo actuales) sin las marcas que lo
     * delatan como app: "; wv" y "Version/4.0". Algunos players de deportes se niegan a andar en WebViews.
     */
    fun userAgent(context: Context): String = cached ?: chromeLike(WebSettings.getDefaultUserAgent(context)).also { cached = it }

    internal fun chromeLike(webViewUa: String): String =
        webViewUa.replace("; wv)", ")").replace(Regex("""\s*Version/\d+(\.\d+)*"""), "")
}
