package com.personal.castly.cast

/**
 * Decide si retomar el video cuando el celular cortó la conexión con el TV al rearmar su red.
 * Un mismo corte cierra varias conexiones a la vez (el GET del video y el HEAD de antes), y una
 * red que se cae cada pocos segundos no tiene que convertirse en un bucle de re-envíos.
 *
 * Lógica pura (el tiempo se pasa como parámetro) para poder testearla.
 */
internal class NetworkDropRecovery(
    private val minIntervalMs: Long = 20_000,
    private val maxPerCast: Int = 30
) {
    enum class Decision {
        /** Volver a mandarle el video al TV desde donde iba. */
        RESUME,
        /** Otra conexión del mismo corte: ya se está retomando. */
        SAME_DROP,
        /** Ya se retomó demasiadas veces en este cast: que falle y se vea el informe. */
        GIVE_UP
    }

    private var lastResumeAt = -1L
    var resumes = 0
        private set

    /** Al empezar cada cast. */
    @Synchronized
    fun reset() {
        lastResumeAt = -1L
        resumes = 0
    }

    @Synchronized
    fun onDrop(now: Long): Decision = when {
        lastResumeAt >= 0 && now - lastResumeAt < minIntervalMs -> Decision.SAME_DROP
        resumes >= maxPerCast -> Decision.GIVE_UP
        else -> {
            lastResumeAt = now
            resumes++
            Decision.RESUME
        }
    }
}
