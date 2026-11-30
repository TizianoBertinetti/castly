package com.personal.castly.core.stream

import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Video que la página recibe por un WebSocket: los players JSMpeg (sportplus.watch y parecidos)
 * reciben MPEG-TS con video MPEG-1 y lo dibujan en un <canvas>, así que no hay URL que el TV pueda
 * pedir. El celular abre el socket con los headers de la página y le pasa los bytes al TV como
 * un .ts continuo. Si el sitio no le acepta el socket (token de un solo uso), [PageRelay] toma lo
 * que recibe el de la propia página.
 */
object WebSocketSource {

    /** Abre un WebSocket propio a [url]. Los errores llegan al leer (o en [ByteQueueStream.awaitData]). */
    fun open(upstream: UpstreamClient, url: String, headers: Map<String, String>, readTimeoutMs: Long = READ_TIMEOUT_MS): ByteQueueStream {
        lateinit var socket: WebSocket
        val stream = ByteQueueStream(readTimeoutMs) { socket.cancel() }
        socket = upstream.openWebSocket(url, headers, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                stream.offer(bytes.toByteArray())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                stream.fail("el WebSocket se cerró ($code${reason.takeIf { it.isNotBlank() }?.let { ", $it" } ?: ""})")
                webSocket.close(code, null)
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

    @Volatile private var wanted: String? = null
    @Volatile private var sink: ByteQueueStream? = null

    fun isWanted(url: String): Boolean = wanted == url

    /** Empieza a pedirle a la página los datos de [url]. El que había antes queda sin datos. */
    @Synchronized
    fun open(url: String, readTimeoutMs: Long = WebSocketSource.READ_TIMEOUT_MS): ByteQueueStream {
        sink?.fail("lo reemplazó otra conexión del TV")
        lateinit var stream: ByteQueueStream
        stream = ByteQueueStream(readTimeoutMs) { release(stream) }
        sink = stream
        wanted = url
        return stream
    }

    fun push(url: String, bytes: ByteArray) {
        if (url == wanted) sink?.offer(bytes)
    }

    @Synchronized
    private fun release(stream: ByteQueueStream) {
        if (sink !== stream) return
        sink = null
        wanted = null
    }
}

/**
 * Los mensajes de un WebSocket leídos como un stream. El primero se corta en el primer paquete TS
 * (0x47) para que el TV no reciba basura al principio. Si el TV lee más lento de lo que llega, se
 * descarta lo más viejo: es en vivo y no tiene sentido quedarse atrás.
 */
class ByteQueueStream(
    private val readTimeoutMs: Long,
    private val onClose: () -> Unit = {}
) : InputStream() {

    private val queue = LinkedBlockingQueue<ByteArray>(MAX_CHUNKS)
    private val firstData = CountDownLatch(1)
    private var current: ByteArray? = null
    private var position = 0
    @Volatile private var aligned = false
    @Volatile private var closed = false
    @Volatile var failure: String? = null
        private set

    fun offer(bytes: ByteArray) {
        if (closed || failure != null) return
        val chunk = if (aligned) bytes else alignToTs(bytes) ?: return
        aligned = true
        while (!queue.offer(chunk)) queue.poll()
        firstData.countDown()
    }

    fun fail(message: String) {
        if (failure != null) return
        failure = message
        queue.offer(END)
        firstData.countDown()
    }

    /** true si llegaron datos en [timeoutMs]; false si no llegó nada o el socket falló antes. */
    fun awaitData(timeoutMs: Long): Boolean {
        firstData.await(timeoutMs, TimeUnit.MILLISECONDS)
        return queue.peek().let { it != null && it !== END }
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (true) {
            val chunk = current
            if (chunk != null && position < chunk.size) {
                val count = minOf(len, chunk.size - position)
                System.arraycopy(chunk, position, b, off, count)
                position += count
                return count
            }
            if (closed) return -1
            val next = queue.poll(readTimeoutMs, TimeUnit.MILLISECONDS)
                ?: throw IOException("el WebSocket no mandó nada en ${readTimeoutMs / 1000} s")
            if (next === END) {
                queue.offer(END) // las próximas lecturas también terminan
                failure?.let { throw IOException(it) }
                return -1
            }
            current = next
            position = 0
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        onClose()
    }

    companion object {
        private const val TS_PACKET = 188
        /** Unos segundos de video: los mensajes de JSMpeg son de pocos KB. */
        private const val MAX_CHUNKS = 2048
        private val END = ByteArray(0)

        /** Desde el primer 0x47 seguido de otro a 188 bytes (o al final); null si no hay ninguno. */
        internal fun alignToTs(bytes: ByteArray): ByteArray? {
            for (i in bytes.indices) {
                if (bytes[i] != SYNC) continue
                val next = i + TS_PACKET
                if (next >= bytes.size || bytes[next] == SYNC) return if (i == 0) bytes else bytes.copyOfRange(i, bytes.size)
            }
            return null
        }

        private const val SYNC: Byte = 0x47
    }
}
