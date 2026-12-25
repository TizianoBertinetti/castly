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

    @Volatile
    private var cachedDesktop: String? = null

    /** Para los pedidos sin WebView de por medio, que no pueden leer la versión instalada: se actualiza acá. */
    private const val CHROME = "140.0.0.0"
    const val DESKTOP = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$CHROME Safari/537.36"
    const val MOBILE = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$CHROME Mobile Safari/537.36"

    private val CHROME_VERSION = Regex("""Chrome/(\d+(?:\.\d+)*)""")

    /**
     * El User-Agent real del WebView (versión de Chrome y modelo actuales) sin las marcas que lo
     * delatan como app: "; wv" y "Version/4.0". Algunos players de deportes se niegan a andar en WebViews.
     */
    fun userAgent(context: Context): String = cached ?: chromeLike(WebSettings.getDefaultUserAgent(context)).also { cached = it }

    /** User-Agent de escritorio con la misma versión real de Chrome para que no parezca bot. */
    fun desktopUserAgent(context: Context): String =
        cachedDesktop ?: desktopLike(WebSettings.getDefaultUserAgent(context)).also { cachedDesktop = it }

    fun userAgent(context: Context, desktopMode: Boolean): String =
        if (desktopMode) desktopUserAgent(context) else userAgent(context)

    internal fun chromeLike(webViewUa: String): String =
        webViewUa.replace("; wv)", ")").replace(Regex("""\s*Version/\d+(\.\d+)*"""), "")

    internal fun desktopLike(webViewUa: String): String {
        val chromeVer = CHROME_VERSION.find(webViewUa)?.groupValues?.get(1) ?: CHROME
        return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chromeVer Safari/537.36"
    }
}
