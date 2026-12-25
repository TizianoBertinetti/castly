package com.personal.castly.core.stream

import android.util.Log
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Subtítulos de una transmisión en vivo: la página los sigue publicando, así que se van bajando
 * mientras alguien los mire. Los tiempos quedan en el reloj propio del video (no desde cero).
 *
 * Se apaga solo: si nadie pide líneas por un rato, deja de bajar.
 */
internal class LiveSubtitles(
    private val url: String,
    private val headers: Map<String, String>,
    private val upstream: UpstreamClient,
    private val clock: () -> Long = System::currentTimeMillis,
    private val pollMs: (Double) -> Long = { (it * 500).toLong().coerceIn(1_500L, 6_000L) }
) : Subtitles.LiveSource {

    private val loader = SubtitleLoader(upstream)
    private val keys = ConcurrentHashMap<String, ByteArray>()
    private val inits = ConcurrentHashMap<HlsInitMap, Mp4Subtitles>()
    private var lastSequence = Long.MIN_VALUE
    @Volatile private var cues: List<Subtitles.Cue> = emptyList()
    @Volatile private var lastAskedMs = 0L
    private var worker: Thread? = null

    override fun current(): List<Subtitles.Cue> {
        lastAskedMs = clock()
        if (worker?.isAlive != true) startWorker()
        return cues
    }

    @Synchronized
    private fun startWorker() {
        if (worker?.isAlive == true) return
        worker = Thread(::follow, "subtitulos-en-vivo").apply { isDaemon = true; start() }
    }

    private fun follow() {
        var failures = 0
        while (clock() - lastAskedMs < IDLE_MS && failures < MAX_FAILURES) {
            val wait = try {
                val live = poll()
                failures = 0
                live ?: return
            } catch (e: Exception) { // es un hilo suelto: lo que no se atrape acá cierra la app
                failures++
                Log.w(TAG, "Subtítulos en vivo: ${e.message}")
                RETRY_MS
            }
            try {
                Thread.sleep(wait)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    /** Baja lo nuevo; devuelve cuánto esperar para volver a mirar, o null si la transmisión terminó. */
    internal fun poll(): Long? {
        val text = upstream.fetchText(url, headers)
        val playlist = HlsPlaylist.parseMedia(text.body, text.finalUrl)
        // La numeración puede volver a empezar si el canal reinicia
        if (playlist.segments.isNotEmpty() && playlist.segments.last().sequence < lastSequence) lastSequence = Long.MIN_VALUE
        val fresh = playlist.segments.filter { it.sequence > lastSequence }.takeLast(FIRST_SEGMENTS)
        for (segment in fresh) {
            // Un pedazo que falla no se vuelve a pedir: para cuando llegue ya pasó
            lastSequence = segment.sequence
            val found = try {
                loader.liveCues(segment, headers, keys, inits)
            } catch (e: Exception) {
                Log.w(TAG, "Se perdió un pedazo de subtítulos: ${e.message}")
                continue
            }
            if (found.isNotEmpty()) cues = Subtitles.merge(listOf(cues, found)).takeLast(MAX_CUES)
        }
        return if (playlist.isLive) pollMs(playlist.targetDurationSec) else null
    }

    private companion object {
        const val TAG = "LiveSubtitles"
        const val IDLE_MS = 60_000L
        const val RETRY_MS = 3_000L
        const val MAX_FAILURES = 20
        /** El video en vivo arranca unos pedazos antes del final. */
        const val FIRST_SEGMENTS = 12
        const val MAX_CUES = 400
    }
}
