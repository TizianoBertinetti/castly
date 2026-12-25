package com.personal.castly.core.stream.convert

import com.personal.castly.core.stream.Subtitles
import com.personal.castly.core.stream.remux.EsKind
import com.personal.castly.core.stream.remux.EsSample
import com.personal.castly.core.stream.remux.EsTrack

/** Convierte los cuadros de una pista. Con estado: lo que entra puede salir varias llamadas después. */
internal interface TrackConverter {
    /** La pista de salida (H.264 o AAC). */
    val output: EsTrack
    fun convert(sample: EsSample, emit: (EsSample) -> Unit)
    /** Entrega lo que quedó adentro. Después se puede seguir convirtiendo. */
    fun flush(emit: (EsSample) -> Unit)
    fun close()
}

/** Crea los conversores; en los tests se reemplaza (MediaCodec solo existe en Android). */
internal interface ConverterFactory {
    fun audio(track: EsTrack): TrackConverter
    /** [cues]: subtítulos a dibujar en el momento dado (en ticks de 90 kHz del video). */
    fun video(track: EsTrack, cues: ((Long) -> String?)?): TrackConverter
}

/**
 * Pasa los cuadros de un video por los conversores que hagan falta. Las pistas que la TV ya
 * entiende siguen de largo sin tocarse.
 */
internal class SampleConverter(
    private val conversion: Conversion,
    private val factory: ConverterFactory,
    private val cues: ((Long) -> String?)? = null,
    private val onProblem: (String) -> Unit = {}
) {
    private class Route(val source: EsTrack, val converter: TrackConverter?)

    private val routes = HashMap<EsKind, Route>()

    private fun routeFor(track: EsTrack, emit: (EsSample) -> Unit): Route {
        val current = routes[track.kind]
        if (current != null && (current.source === track || current.source.sameFormat(track))) return current
        current?.converter?.let { it.flush(emit); it.close() }
        val converter = try {
            when {
                conversion.convertsAudio(track) -> factory.audio(track)
                conversion.convertsVideo(track, cues != null) -> factory.video(track, cues)
                else -> null
            }
        } catch (e: ConversionException) {
            // El sonido que no se puede convertir va como vino: quizás la TV lo entienda
            onProblem(e.message.orEmpty())
            if (track.kind == EsKind.VIDEO && track.streamType > 0xFF) throw e
            null
        }
        return Route(track, converter).also { routes[track.kind] = it }
    }

    /** La pista que va a recibir la TV en lugar de [track]; null si no entra en un MPEG-TS. */
    fun outputOf(track: EsTrack): EsTrack? {
        val output = routeFor(track) {}.converter?.output ?: track
        return output.takeIf { it.streamType <= 0xFF }
    }

    fun convert(samples: List<EsSample>, emit: (EsSample) -> Unit) {
        for (sample in samples) {
            val converter = routeFor(sample.track, emit).converter
            if (converter == null) emit(sample) else converter.convert(sample, emit)
        }
    }

    /** Antes de un corte en los tiempos del video, y al terminar. */
    fun flush(emit: (EsSample) -> Unit) = routes.values.forEach { it.converter?.flush(emit) }

    fun close() {
        routes.values.forEach { runCatching { it.converter?.close() } }
        routes.clear()
    }
}

/**
 * La imagen convertida sale con demora (un segundo a 24 cuadros). Si el sonido no la espera, cada
 * pedazo retrocede en el tiempo y el reloj que ve la TV se dispara.
 */
internal class AudioHold(private val out: MutableList<EsSample>) {
    private val waiting = ArrayDeque<EsSample>()

    fun add(sample: EsSample) {
        if (sample.track.kind != EsKind.VIDEO) {
            waiting += sample
            return
        }
        out += sample
        while (waiting.isNotEmpty() && waiting.first().dts <= sample.dts) out += waiting.removeFirst()
    }

    /** Ya no viene más imagen: sale todo el sonido que quedaba. */
    fun drain() {
        out += waiting
        waiting.clear()
    }
}

/** El texto que va en pantalla en un momento; las líneas que se pisan salen juntas. */
internal class CueFinder(private val track: () -> Subtitles.Track?) {
    fun at(videoMs: Long): String? {
        val current = track() ?: return null
        var time = videoMs - current.shiftMs
        val cues = current.cues
        // En vivo cuenta el reloj del video, que da la vuelta cada 26,5 h
        if (current.live != null && cues.isNotEmpty()) {
            val last = cues.last().startMs
            if (time - last > CLOCK_WRAP_MS / 2) time -= CLOCK_WRAP_MS else if (last - time > CLOCK_WRAP_MS / 2) time += CLOCK_WRAP_MS
        }
        // Las líneas vienen por orden de inicio: se busca la última que ya empezó y se mira hacia atrás
        var low = 0
        var high = cues.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (cues[mid].startMs <= time) low = mid + 1 else high = mid
        }
        val visible = ArrayList<String>()
        for (i in low - 1 downTo maxOf(0, low - LOOK_BACK)) if (cues[i].endMs > time) visible += cues[i].text
        return visible.asReversed().distinct().joinToString("\n").takeIf { it.isNotBlank() }
    }

    private companion object {
        const val LOOK_BACK = 12
        const val CLOCK_WRAP_MS = (1L shl 33) / 90L
    }
}
