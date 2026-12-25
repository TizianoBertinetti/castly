package com.personal.castly.core.stream

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Distribuidor en vivo de paquetes MPEG-TS generados por el codificador de pantalla hacia una o
 * varias conexiones HTTP del TV (soporta reconexiones y relleno nulo con pantalla estática).
 */
class ScreenMirrorHub(private val keepaliveMs: Long = DEFAULT_KEEPALIVE_MS) {

    @Volatile var onRequestKeyframe: (() -> Unit)? = null
    @Volatile private var lastKeyframe: ByteArray? = null
    @Volatile private var closed = false
    @Volatile private var closeReason: String? = null
    private val clients = CopyOnWriteArrayList<ClientStream>()
    private val publishLock = Any()

    fun publish(bytes: ByteArray, isKeyframe: Boolean) {
        if (closed || bytes.isEmpty()) return
        synchronized(publishLock) {
            if (closed) return
            if (isKeyframe) lastKeyframe = bytes
            for (client in clients) {
                client.offer(bytes, isKeyframe)
            }
        }
    }

    fun openStream(
        cancelled: AtomicBoolean = AtomicBoolean(false),
        readTimeoutMs: Long = DEFAULT_READ_TIMEOUT_MS
    ): ClientStream {
        val stream = ClientStream(cancelled, readTimeoutMs, keepaliveMs) { clients.remove(it) }
        synchronized(publishLock) {
            if (closed) {
                stream.closeWithReason(closeReason)
                return stream
            }
            clients += stream
            lastKeyframe?.let { cachedKey ->
                stream.offer(cachedKey, isKeyframe = true)
                // Es una foto vieja para no arrancar en negro: lo que sigue depende del próximo cuadro completo
                stream.waitForKeyframe()
            }
        }
        onRequestKeyframe?.invoke()
        return stream
    }

    fun close(reason: String? = null) {
        synchronized(publishLock) {
            if (closed) return
            closed = true
            closeReason = reason
            for (client in clients) {
                client.closeWithReason(reason)
            }
            clients.clear()
        }
    }

    class ClientStream internal constructor(
        private val cancelled: AtomicBoolean,
        private val readTimeoutMs: Long,
        private val keepaliveMs: Long,
        private val onDispose: (ClientStream) -> Unit
    ) : InputStream() {

        private val queue = LinkedBlockingQueue<ByteArray>(MAX_CHUNKS)
        private val firstData = CountDownLatch(1)
        private val offerLock = Any()
        @Volatile private var waitingKeyframe = true
        @Volatile private var closed = false
        @Volatile private var reason: String? = null
        private var sentAnyData = false
        private var current: ByteArray? = null
        private var position = 0
        private var lastDataAtMs = System.currentTimeMillis()

        internal fun waitForKeyframe() = synchronized(offerLock) { waitingKeyframe = true }

        internal fun offer(bytes: ByteArray, isKeyframe: Boolean) {
            synchronized(offerLock) {
                if (closed || cancelled.get() || bytes.isEmpty()) return
                if (waitingKeyframe) {
                    if (!isKeyframe) return
                    waitingKeyframe = false
                }
                if (!queue.offer(bytes)) {
                    // El TV se atrasó demasiado: se vacía la cola y espera un keyframe nuevo (baja latencia)
                    queue.clear()
                    if (isKeyframe) {
                        queue.offer(bytes)
                    } else {
                        waitingKeyframe = true
                        return
                    }
                }
                firstData.countDown()
            }
        }

        internal fun closeWithReason(message: String?) {
            synchronized(offerLock) {
                if (reason == null && message != null) reason = message
                closed = true
                queue.clear()
                queue.offer(END)
                firstData.countDown()
            }
        }

        fun awaitData(timeoutMs: Long, cancelFlag: AtomicBoolean? = this.cancelled): Boolean {
            if (closed || cancelFlag?.get() == true) return false
            val deadline = System.currentTimeMillis() + timeoutMs
            while (!closed && cancelFlag?.get() != true) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) break
                if (firstData.await(minOf(remaining, POLL_SLICE_MS), TimeUnit.MILLISECONDS)) break
            }
            if (closed || cancelFlag?.get() == true) return false
            return queue.peek().let { it != null && it !== END }
        }

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val waitDeadline = System.currentTimeMillis() + readTimeoutMs
            while (true) {
                val chunk = current
                if (chunk != null && position < chunk.size) {
                    val count = minOf(len, chunk.size - position)
                    System.arraycopy(chunk, position, b, off, count)
                    position += count
                    sentAnyData = true
                    lastDataAtMs = System.currentTimeMillis()
                    return count
                }
                if (closed || cancelled.get()) return -1
                val now = System.currentTimeMillis()
                if (!sentAnyData && now >= waitDeadline) {
                    throw IOException("Sin cuadros de pantalla en ${readTimeoutMs / 1000} s")
                }
                val slice = if (sentAnyData) {
                    val untilKeepalive = (lastDataAtMs + keepaliveMs - now).coerceAtLeast(1L)
                    minOf(untilKeepalive, POLL_SLICE_MS)
                } else {
                    minOf((waitDeadline - now).coerceAtLeast(1L), POLL_SLICE_MS)
                }
                val next = queue.poll(slice, TimeUnit.MILLISECONDS)
                if (next == null) {
                    if (sentAnyData && !closed && !cancelled.get() &&
                        System.currentTimeMillis() - lastDataAtMs >= keepaliveMs
                    ) {
                        current = ScreenMirrorMuxer.NULL_TS_PACKET
                        position = 0
                        lastDataAtMs = System.currentTimeMillis()
                    }
                    continue
                }
                if (next === END) {
                    queue.offer(END)
                    return -1
                }
                current = next
                position = 0
            }
        }

        override fun close() {
            closeWithReason(null)
            onDispose(this)
        }
    }

    companion object {
        private const val MAX_CHUNKS = 128
        private const val POLL_SLICE_MS = 100L
        const val DEFAULT_KEEPALIVE_MS = 1_500L
        const val DEFAULT_READ_TIMEOUT_MS = 20_000L
        private val END = ByteArray(0)
    }
}
