package com.personal.castly.core.stream

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Lo que pasó con el video de un cast: qué le pidió el TV al celular, cuánto recibió y qué falló al
 * bajarlo de la página. Es la base del informe que se manda cuando un cast no anda: el TV puede
 * estar en otra casa y no hay logs para mirar.
 *
 * Se comparte entre todos los streams del cast (los saltos de HLS arman un stream nuevo).
 */
class StreamStats(private val clock: () -> Long = System::currentTimeMillis) {

    val startedAt: Long = clock()

    /** Una conexión del TV al servidor del celular. */
    class Connection internal constructor(
        val number: Int,
        /** ms desde [startedAt]. */
        val atMs: Long,
        val method: String,
        val range: String?,
        val userAgent: String?,
        val stats: StreamStats
    ) {
        private val openedAt = stats.clock()
        private val sent = AtomicLong()
        private val sendingNs = AtomicLong()
        private val waitingNs = AtomicLong()
        private val firstMegabyteSendingNs = AtomicLong(-1)

        /** ms desde el pedido hasta el primer byte de video; -1 si no llegó ninguno. */
        @Volatile var firstByteMs = -1L
            private set
        @Volatile var durationMs = -1L
            private set
        /** Cómo terminó; null mientras sigue abierta. */
        @Volatile var end: String? = null
            private set

        val bytes: Long get() = sent.get()
        /** Tiempo trabado mandándole al TV: Wi-Fi lento, o el TV que dejó de leer (buffer lleno o no puede abrirlo). */
        val sendingMs: Long get() = sendingNs.get() / 1_000_000
        /** Tiempo sin video para mandar porque la página no lo entregaba a tiempo. */
        val waitingSourceMs: Long get() = waitingNs.get() / 1_000_000
        /** Lo que tardó en salir el primer MB: antes de arrancar el TV lee todo lo que puede, así que mide el Wi-Fi. */
        val firstMegabyteSendingMs: Long get() = firstMegabyteSendingNs.get().let { if (it < 0) -1 else it / 1_000_000 }

        /** Se le mandaron [count] bytes de video al TV, en [elapsedNs]. */
        fun sent(count: Int, elapsedNs: Long) {
            if (firstByteMs < 0) firstByteMs = stats.clock() - openedAt
            val total = sendingNs.addAndGet(elapsedNs)
            stats.sentToTv.addAndGet(count.toLong())
            if (sent.addAndGet(count.toLong()) >= MEGABYTE) firstMegabyteSendingNs.compareAndSet(-1, total)
        }

        /** Se esperó [elapsedNs] a que la página entregara más video. */
        fun waited(elapsedNs: Long) {
            waitingNs.addAndGet(elapsedNs)
        }

        fun finish(how: String) {
            if (end != null) return
            durationMs = stats.clock() - openedAt
            end = how
            if (how.startsWith(MediaStreamServer.PHONE_NETWORK_DROP)) stats.lastPhoneDropAtMs = maxOf(stats.lastPhoneDropAtMs, atMs)
        }
    }

    val connections: MutableList<Connection> = CopyOnWriteArrayList()
    private val connectionCount = AtomicInteger()

    /** Cuándo empezó la última conexión que cortó el celular: [connections] guarda solo las primeras. */
    @Volatile var lastPhoneDropAtMs = -1L
        private set

    /** Problemas al bajar el video de la página, con el ms (desde [startedAt]) en que pasaron. */
    val sourceErrors: MutableList<Pair<Long, String>> = CopyOnWriteArrayList()
    private val sourceErrorCount = AtomicInteger()
    val totalSourceErrors: Int get() = sourceErrorCount.get()

    private val segments = AtomicInteger()
    private val segmentBytes = AtomicLong()
    private val segmentMs = AtomicLong()
    private val slowestSegment = AtomicLong()
    private val dropped = AtomicInteger()
    /** ms desde [startedAt] hasta el primer segmento bajado; -1 si ninguno. */
    @Volatile var firstSegmentMs = -1L
        private set

    val segmentsLoaded: Int get() = segments.get()
    val segmentsDropped: Int get() = dropped.get()
    val segmentBytesLoaded: Long get() = segmentBytes.get()
    val slowestSegmentMs: Long get() = slowestSegment.get()

    /** Velocidad a la que la página entregó los segmentos (cada descarga por separado), en kbps; null sin datos. */
    val sourceKbps: Long? get() = segmentMs.get().takeIf { it > 0 }?.let { segmentBytes.get() * 8 / it }

    fun connect(method: String, range: String?, userAgent: String?): Connection {
        val connection = Connection(connectionCount.incrementAndGet(), now(), method, range, userAgent, this)
        if (connections.size < MAX_CONNECTIONS) connections += connection
        return connection
    }

    val totalConnections: Int get() = connectionCount.get()

    private val sentToTv = AtomicLong()
    /** Video mandado al TV entre todas las conexiones: si crece, el TV sigue ahí aunque no conteste las consultas. */
    val totalBytesSent: Long get() = sentToTv.get()

    fun segmentLoaded(bytes: Int, elapsedMs: Long) {
        if (segments.incrementAndGet() == 1) firstSegmentMs = now()
        segmentBytes.addAndGet(bytes.toLong())
        segmentMs.addAndGet(elapsedMs)
        slowestSegment.accumulateAndGet(elapsedMs, ::maxOf)
    }

    /** El último problema que hizo perder video (no un reintento que después anduvo): ms y mensaje. */
    @Volatile var lastLoss: Pair<Long, String>? = null
        private set

    fun segmentDropped(sequence: Long, attempts: Int) {
        dropped.incrementAndGet()
        sourceError("Segmento $sequence perdido tras $attempts intentos", lostVideo = true)
    }

    /** @param lostVideo el TV se quedó sin ese pedazo de video (o sin el resto). */
    fun sourceError(message: String, lostVideo: Boolean = false) {
        val at = now()
        if (lostVideo) lastLoss = at to message
        if (sourceErrorCount.incrementAndGet() <= MAX_SOURCE_ERRORS) sourceErrors += at to message
    }

    /**
     * Cuándo y por qué el stream terminó antes de tiempo porque la página dejó de entregar el video;
     * null si no pasó. Para el TV es un fin normal: sin esto parecía que la película había terminado.
     */
    @Volatile var sourceEnded: Pair<Long, String>? = null
        private set

    fun sourceEnded(message: String) {
        sourceEnded = now() to message
        sourceError(message, lostVideo = true)
    }

    private fun now() = clock() - startedAt

    companion object {
        const val MEGABYTE = 1_048_576L
        private const val MAX_CONNECTIONS = 30
        private const val MAX_SOURCE_ERRORS = 12
    }
}
