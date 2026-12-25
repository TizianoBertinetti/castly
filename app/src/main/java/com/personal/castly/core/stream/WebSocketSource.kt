package com.personal.castly.core.stream

import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Video que la página recibe por un WebSocket: los players JSMpeg reciben MPEG-TS con video MPEG-1
 * y lo dibujan en un <canvas>, así que no hay URL que el TV pueda pedir. El celular abre el socket
 * con los headers de la página y le pasa los bytes al TV como un .ts continuo. Si el sitio no le
 * acepta el socket (token de un solo uso), [PageRelay] toma lo que recibe el de la propia página.
 */
object WebSocketSource {

    /** Abre un WebSocket propio a [url]. Los errores llegan al leer (o en [ByteQueueStream.awaitData]). */
    fun open(
        upstream: UpstreamClient,
        url: String,
        headers: Map<String, String>,
        readTimeoutMs: Long = READ_TIMEOUT_MS,
        cancelled: AtomicBoolean? = null
    ): ByteQueueStream {
        lateinit var socket: WebSocket
        val stream = ByteQueueStream(readTimeoutMs, cancelled) { socket.cancel() }
        socket = upstream.openWebSocket(url, headers, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                stream.offer(bytes.toByteArray())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                stream.fail("el WebSocket se cerró ($code${reason.takeIf { it.isNotBlank() }?.let { ", $it" } ?: ""})")
                val closeCode = if (code in 1000..4999 && code != 1005 && code != 1006 && code != 1015) code else 1000
                runCatching { webSocket.close(closeCode, null) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                stream.fail("el WebSocket falló: " + (response?.let { "HTTP ${it.code}" } ?: t.message ?: t.javaClass.simpleName))
            }
        })
        return stream
    }

    /** Tope sin datos una vez que el video arrancó: un partido en vivo manda varias veces por segundo. */
    const val READ_TIMEOUT_MS = 20_000L
}

/**
 * Lo que el sitio no le acepta al celular lo recibe igual el WebSocket de la página: el script del
 * navegador pregunta [isWanted] y, si sí, pasa cada mensaje en base64. Solo anda mientras la página
 * siga abierta en Castly.
 */
object PageRelay {

    private class Slot(val url: String, val sink: ByteQueueStream)
    @Volatile private var active: Slot? = null

    fun isWanted(url: String): Boolean = active?.url == url

    /** true mientras haya una pestaña retransmitiendo un WebSocket JSMpeg al TV. */
    fun isActive(): Boolean = active != null

    /** Empieza a pedirle a la página los datos de [url]. El que había antes queda sin datos. */
    @Synchronized
    fun open(
        url: String,
        readTimeoutMs: Long = WebSocketSource.READ_TIMEOUT_MS,
        cancelled: AtomicBoolean? = null
    ): ByteQueueStream {
        active?.sink?.fail("lo reemplazó otra conexión del TV")
        lateinit var stream: ByteQueueStream
        stream = ByteQueueStream(readTimeoutMs, cancelled) { release(stream) }
        active = Slot(url, stream)
        return stream
    }

    fun push(url: String, bytes: ByteArray) {
        val current = active ?: return
        if (current.url == url) current.sink.offer(bytes)
    }

    @Synchronized
    private fun release(stream: ByteQueueStream) {
        if (active?.sink === stream) active = null
    }
}

/**
 * Los mensajes de un WebSocket leídos como un stream. El primero se corta en el primer paquete TS
 * (0x47) para que el TV no reciba basura al principio. Cada mensaje encolado es múltiplo exacto de
 * 188 B, así si el TV lee más lento de lo que llega y se descarta lo más viejo nunca queda desalineado.
 */
class ByteQueueStream(
    private val readTimeoutMs: Long,
    private val cancelled: AtomicBoolean? = null,
    private val onClose: () -> Unit = {}
) : InputStream() {

    private val queue = LinkedBlockingQueue<ByteArray>()
    private val queuedBytes = AtomicLong()
    private val firstData = CountDownLatch(1)
    private val offerLock = Any()
    private val alignBuf = ByteArrayOutputStream()
    private var remainder = ByteArray(0)
    private var current: ByteArray? = null
    private var position = 0
    @Volatile private var aligned = false
    @Volatile private var closed = false
    @Volatile var failure: String? = null
        private set

    fun offer(message: ByteArray) {
        synchronized(offerLock) {
            if (closed || failure != null || cancelled?.get() == true || message.isEmpty()) return
            val bytes = try {
                gunzipIfNeeded(message)
            } catch (_: IOException) {
                return // un mensaje roto: se pierde ese pedazo, no el video
            }
            if (bytes.isEmpty()) return
            val chunk = if (!aligned) {
                alignBuf.write(bytes)
                val acc = alignBuf.toByteArray()
                val hit = alignToTs(acc)
                if (hit == null) {
                    // Recién después de buscar en todo: el primer mensaje puede ser largo y traer el comienzo
                    if (acc.size > TS_PACKET * 8) {
                        alignBuf.reset()
                        alignBuf.write(acc, acc.size - TS_PACKET * 2, TS_PACKET * 2)
                    }
                    return
                }
                aligned = true
                alignBuf.reset()
                val alignedLen = (hit.size / TS_PACKET) * TS_PACKET
                remainder = if (alignedLen < hit.size) hit.copyOfRange(alignedLen, hit.size) else ByteArray(0)
                if (alignedLen == 0) return
                if (alignedLen == hit.size) hit else hit.copyOfRange(0, alignedLen)
            } else {
                val combined = if (remainder.isEmpty()) bytes else remainder + bytes
                val alignedLen = (combined.size / TS_PACKET) * TS_PACKET
                remainder = if (alignedLen < combined.size) combined.copyOfRange(alignedLen, combined.size) else ByteArray(0)
                if (alignedLen == 0) return
                if (alignedLen == combined.size) combined else combined.copyOfRange(0, alignedLen)
            }
            queue.offer(chunk)
            // Algunos sitios mandan pedazos de casi 1 MB: el tope va por bytes, no por mensajes
            if (queuedBytes.addAndGet(chunk.size.toLong()) > MAX_QUEUED_BYTES) {
                while (queuedBytes.get() > MAX_QUEUED_BYTES && queue.size > 1) {
                    val oldest = queue.poll() ?: break
                    queuedBytes.addAndGet(-oldest.size.toLong())
                }
            }
            firstData.countDown()
        }
    }

    fun fail(message: String) {
        if (failure != null) return
        failure = message
        enqueueEnd()
        firstData.countDown()
    }

    private fun enqueueEnd() {
        while (!queue.offer(END)) queue.poll()
    }

    /** true si llegaron datos en [timeoutMs]; false si no llegó nada, se canceló o el socket falló antes. */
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
        val deadline = System.currentTimeMillis() + readTimeoutMs
        while (true) {
            val chunk = current
            if (chunk != null && position < chunk.size) {
                val count = minOf(len, chunk.size - position)
                System.arraycopy(chunk, position, b, off, count)
                position += count
                return count
            }
            if (closed || cancelled?.get() == true) return -1
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0L) throw IOException("el WebSocket no mandó nada en ${readTimeoutMs / 1000} s")
            val next = queue.poll(minOf(remaining, POLL_SLICE_MS), TimeUnit.MILLISECONDS) ?: continue
            if (next === END) {
                enqueueEnd() // las próximas lecturas también terminan
                if (!closed && cancelled?.get() != true) failure?.let { throw IOException(it) }
                return -1
            }
            queuedBytes.addAndGet(-next.size.toLong())
            current = next
            position = 0
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        enqueueEnd()
        firstData.countDown()
        onClose()
    }

    companion object {
        private const val TS_PACKET = 188
        private const val POLL_SLICE_MS = 100L
        /** Unos cuantos segundos de video en vivo; lo que pase de esto se descarta (lo más viejo). */
        private const val MAX_QUEUED_BYTES = 16L * 1024 * 1024
        private val END = ByteArray(0)

        private const val MAX_MESSAGE_BYTES = 16 * 1024 * 1024

        /** Algunos sitios mandan cada mensaje del WebSocket comprimido con gzip (1f 8b). */
        internal fun gunzipIfNeeded(bytes: ByteArray): ByteArray {
            if (bytes.size < 2 || bytes[0] != 0x1F.toByte() || bytes[1] != 0x8B.toByte()) return bytes
            return GZIPInputStream(bytes.inputStream()).use { input ->
                val out = java.io.ByteArrayOutputStream(bytes.size * 2)
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    // El mensaje lo manda el sitio: uno que se infla sin fin no puede llenar la memoria
                    if (out.size() > MAX_MESSAGE_BYTES) throw java.io.IOException("Mensaje comprimido demasiado grande")
                }
                out.toByteArray()
            }
        }

        /** Desde el primer 0x47 seguido de otro a 188 bytes (o al completar un paquete exacto); null si no hay ninguno. */
        internal fun alignToTs(bytes: ByteArray): ByteArray? {
            if (bytes.size < TS_PACKET) return null
            for (i in 0 until bytes.size - TS_PACKET) {
                if (bytes[i] == SYNC && bytes[i + TS_PACKET] == SYNC) {
                    return if (i == 0) bytes else bytes.copyOfRange(i, bytes.size)
                }
            }
            if (bytes.size < TS_PACKET * 2) {
                val offset = bytes.size - TS_PACKET
                if (bytes[offset] == SYNC) return if (offset == 0) bytes else bytes.copyOfRange(offset, bytes.size)
            }
            return null
        }

        private const val SYNC: Byte = 0x47
    }
}
