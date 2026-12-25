package com.personal.castly.cast

/**
 * Se da cuenta de que la tele se traba: la posición deja de avanzar sin que nadie haya puesto pausa.
 * Si pasa seguido (o una traba larga), conviene bajar la calidad.
 *
 * Lógica pura (el tiempo se pasa como parámetro) para poder testearla.
 */
internal class StallDetector(
    /** Sin avanzar este tiempo cuenta como una traba (cortitas las hay siempre). */
    private val stallMs: Long = 5_000,
    /** Trabas dentro de esta ventana para bajar la calidad. */
    private val windowMs: Long = 3 * 60_000,
    private val stallsToAct: Int = 2,
    /** Una sola traba así de larga ya alcanza. */
    private val longStallMs: Long = 15_000
) {
    private var lastPosition = -1L
    private var lastAdvanceAt = -1L
    private var stalledSince = -1L
    private var actedOnThisStall = false
    private var sawProgress = false
    private val stalls = ArrayDeque<Long>()

    /** Al castear y tras cada salto o cambio de calidad (el TV arranca de nuevo). */
    fun reset() {
        lastPosition = -1L
        lastAdvanceAt = -1L
        stalledSince = -1L
        actedOnThisStall = false
        sawProgress = false
        stalls.clear()
    }

    /** @return true si conviene bajar la calidad ahora. */
    fun update(now: Long, state: String?, positionMs: Long?): Boolean {
        // En pausa, sin respuesta o parado no hay nada que medir
        if (state == null || positionMs == null || state == "PAUSED_PLAYBACK" || state == "STOPPED" || state == "NO_MEDIA_PRESENT") {
            lastAdvanceAt = now
            stalledSince = -1L
            return false
        }
        if (positionMs > lastPosition) {
            if (lastPosition >= 0) sawProgress = true
            lastPosition = positionMs
            lastAdvanceAt = now
            stalledSince = -1L
            actedOnThisStall = false
            return false
        }
        // Retrocedieron con el control de la tele (el 0:00 es pasajero en algunas al cargar)
        if (positionMs in 1 until lastPosition - REWIND_MS) {
            lastPosition = positionMs
            lastAdvanceAt = now
            stalledSince = -1L
            return false
        }
        // Hasta que arranca, el TV todavía está cargando: eso no es trabarse
        if (!sawProgress || lastAdvanceAt < 0) return false
        val stuckFor = now - lastAdvanceAt
        if (stuckFor < stallMs) return false
        if (stalledSince < 0) {
            stalledSince = now
            stalls.addLast(now)
            while (stalls.isNotEmpty() && now - stalls.first() > windowMs) stalls.removeFirst()
        }
        if (actedOnThisStall) return false
        if (stalls.size >= stallsToAct || stuckFor >= longStallMs) {
            actedOnThisStall = true
            stalls.clear()
            return true
        }
        return false
    }

    private companion object {
        const val REWIND_MS = 5_000L
    }
}
