package com.personal.castly.cast

/**
 * Decide, con lo que reporta el TV en cada consulta, si la sesión de cast sigue viva. Sin esto la
 * app mostraba "Cargando en el TV…" para siempre cuando el TV no podía abrir el video, se apagaba
 * o pasaba a reproducir otra cosa, y el servicio quedaba corriendo.
 *
 * Lógica pura (el tiempo se pasa como parámetro) para poder testearla.
 */
internal class PlaybackWatcher(
    private val lostAfterMs: Long = 15_000,
    private val stoppedAfterMs: Long = 3_000,
    private val openTimeoutMs: Long = 20_000,
    private val loadingTimeoutMs: Long = 90_000,
    private val noRequestTimeoutMs: Long = 30_000
) {
    /**
     * Lo que contestó el TV; [state] null = no contestó. [tvAsked]: si el TV ya le pidió el video
     * al celular desde el último envío (null si no se sabe, p. ej. si lo busca directo en internet).
     * [tvReceiving]: si el TV recibió video del celular desde la consulta anterior.
     */
    data class Sample(
        val state: String?,
        val status: String? = null,
        val trackUri: String? = null,
        val tvAsked: Boolean? = null,
        val tvReceiving: Boolean = false
    )

    private var startedAt = -1L
    private var lastAnswerAt = -1L
    private var stoppedSince = -1L
    private var foreignSince = -1L
    private var reachedPlaying = false

    /** Al castear y tras cada seek de HLS (el TV vuelve a cargar desde cero). */
    fun restart(now: Long) {
        startedAt = now
        lastAnswerAt = now
        stoppedSince = -1L
        foreignSince = -1L
        reachedPlaying = false
    }

    /**
     * @param ownHost IP del celular: si el TV reproduce una URL que no la contiene, es de otra app.
     * @return null si la sesión sigue; si no, el motivo para mostrarle al usuario.
     */
    fun check(now: Long, sample: Sample, ownHost: String?): String? {
        if (startedAt < 0) restart(now)
        val state = sample.state
        if (state == null) {
            // Con el Wi-Fi flojo las consultas fallan aunque el TV siga bajando el video: no se perdió
            if (sample.tvReceiving) lastAnswerAt = now
            return if (now - lastAnswerAt >= lostAfterMs) LOST else null
        }
        lastAnswerAt = now

        // Un TV que acepta el video y nunca lo pide no lo va a pedir más: el Philips 43PFG5102
        // queda así en TRANSITIONING hasta que lo desenchufan. Mejor avisar ya que esperar 90 s.
        if (sample.tvAsked == false && !reachedPlaying && now - startedAt >= noRequestTimeoutMs) return NEVER_REQUESTED

        val uri = sample.trackUri
        val foreign = ownHost != null && uri != null && uri.startsWith("http", ignoreCase = true) &&
            !isOwn(uri, ownHost) && state in ACTIVE_STATES
        if (foreign) {
            if (foreignSince < 0) foreignSince = now
            if (now - foreignSince >= stoppedAfterMs) return OTHER_CONTENT
        } else {
            foreignSince = -1L
        }

        when (state) {
            "PLAYING", "PAUSED_PLAYBACK" -> {
                reachedPlaying = true
                stoppedSince = -1L
            }
            "STOPPED", "NO_MEDIA_PRESENT" -> {
                if (stoppedSince < 0) stoppedSince = now
                val stoppedFor = now - stoppedSince
                val error = sample.status.equals("ERROR_OCCURRED", ignoreCase = true)
                when {
                    reachedPlaying && stoppedFor >= stoppedAfterMs -> return if (error) TV_ERROR else STOPPED_ON_TV
                    // Antes de arrancar algunos TVs pasan unos segundos por STOPPED: se espera más
                    !reachedPlaying && error && stoppedFor >= stoppedAfterMs -> return COULD_NOT_PLAY
                    !reachedPlaying && stoppedFor >= openTimeoutMs -> return COULD_NOT_PLAY
                }
            }
            else -> {
                stoppedSince = -1L
                if (!reachedPlaying && now - startedAt >= loadingTimeoutMs) return COULD_NOT_PLAY
            }
        }
        return null
    }

    companion object {
        private val ACTIVE_STATES = setOf("PLAYING", "PAUSED_PLAYBACK", "TRANSITIONING")
        private val IDLE_STATES = setOf("STOPPED", "NO_MEDIA_PRESENT")

        /**
         * Si conviene mandarle el video de nuevo en vez de dar el error: el TV no llegó a reproducir
         * pero quedó libre y sin error (p. ej. la página tardó en entregar el principio). Con un
         * error, o con el TV todavía cargando, repetir no cambia nada.
         */
        fun worthResending(reason: String, last: Sample): Boolean =
            reason == COULD_NOT_PLAY && last.state in IDLE_STATES && !last.status.equals("ERROR_OCCURRED", ignoreCase = true)
        const val LOST = "Se perdió la conexión con el TV."
        const val OTHER_CONTENT = "El TV pasó a reproducir otra cosa."
        const val STOPPED_ON_TV = "El TV dejó de reproducir el video."
        const val TV_ERROR = "El TV cortó la reproducción por un error."
        const val COULD_NOT_PLAY = "El TV aceptó el video pero no lo pudo reproducir."
        const val NEVER_REQUESTED = "El TV aceptó el video pero nunca lo fue a buscar."
    }
}

/** Compara el host entero: 192.168.1.5 no es 192.168.1.50. */
private fun isOwn(uri: String, ownHost: String): Boolean {
    val host = runCatching { java.net.URI(uri).host }.getOrNull() ?: return uri.contains(ownHost)
    return host.trim('[', ']').equals(ownHost, ignoreCase = true)
}
