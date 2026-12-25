package com.personal.castly.core.episodes

import android.webkit.WebView
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import kotlin.coroutines.resume

/** Lee los links de la página abierta que podrían llevar al próximo capítulo (ver [NextEpisodeFinder]). */
object PageLinks {

    /** La dirección del próximo capítulo según la página abierta en [webView], o null. Hilo principal. */
    suspend fun nextEpisode(webView: WebView): String? {
        val page = webView.url?.takeIf { it.startsWith("http", ignoreCase = true) } ?: return null
        // Si la página se cuelga o se cae, el WebView no contesta nunca
        val json = withTimeoutOrNull(TIMEOUT_MS) {
            suspendCancellableCoroutine<String?> { cont ->
                webView.evaluateJavascript(SCRIPT) { if (cont.isActive) cont.resume(it) }
            }
        }
        return NextEpisodeFinder.find(page, parse(json))
    }

    private fun parse(json: String?): List<NextEpisodeFinder.Link> = runCatching {
        val array = JSONArray(json ?: return emptyList())
        (0 until array.length()).map { i ->
            val link = array.getJSONArray(i)
            NextEpisodeFinder.Link(link.getString(0), link.getString(1), link.getString(2), link.getString(3))
        }
    }.getOrDefault(emptyList())

    private const val TIMEOUT_MS = 3_000L

    /** Solo links con algún número o que dicen "siguiente", recortados: hay páginas con miles de links. */
    private const val SCRIPT = """
(function () {
  var out = [];
  try {
    var els = document.querySelectorAll('a[href], link[rel~="next"][href], option[value], [data-href]');
    for (var i = 0; i < els.length && out.length < 800; i++) {
      var e = els[i], href = e.href;
      if (!href) {
        var raw = e.getAttribute('data-href') || e.getAttribute('value') || '';
        if (!/^(https?:\/\/|\/)/i.test(raw)) continue;
        try { href = new URL(raw, location.href).href; } catch (x) { continue; }
      }
      href = String(href);
      if (href.length > 600 || !/^https?:/i.test(href)) continue;
      var icon = e.querySelector ? e.querySelector('i, svg, img, span') : null;
      var hint = [e.title, e.getAttribute('aria-label'), e.className, e.id,
        icon && icon.getAttribute('class'), icon && icon.getAttribute('alt')]
        .filter(function (v) { return typeof v === 'string'; }).join(' ').slice(0, 200);
      var text = String(e.textContent || '').replace(/\s+/g, ' ').trim().slice(0, 100);
      var rel = String(e.rel || '');
      if (!/\d/.test(href) && !/next|siguiente|pr[oó]ximo/i.test(text + ' ' + hint + ' ' + rel)) continue;
      out.push([href, text, rel, hint]);
    }
  } catch (x) {}
  return out;
})();
"""
}
