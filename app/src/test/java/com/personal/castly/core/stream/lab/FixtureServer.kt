package com.personal.castly.core.stream.lab

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Servidor HTTP mínimo que hace de CDN: sirve archivos de [root] (con soporte de Range para
 * EXT-X-BYTERANGE) y permite pisar rutas para simular fallas, segmentos camuflados o un vivo.
 */
class FixtureServer(private val root: File) : AutoCloseable {

    class Response(
        val status: Int,
        val body: ByteArray,
        val contentType: String = "application/octet-stream",
        /** Para una redirección (302). */
        val location: String? = null
    )

    /** Devuelve una respuesta propia para la ruta o null para servir el archivo. */
    var override: (path: String) -> Response? = { null }

    val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
    @Volatile var lastCookie: String? = null

    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val baseUrl = "http://127.0.0.1:${server.localPort}/"

    init {
        thread(isDaemon = true, name = "fixture-server") {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { handle(socket) }
            }
        }
    }

    fun file(path: String): ByteArray = File(root, path).readBytes()

    private fun handle(socket: Socket) = socket.use { s ->
        val reader = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        // Una conexión que se cierra sin pedir nada no es un pedido
        val path = (reader.readLine() ?: return@use).split(' ').getOrElse(1) { "/" }.substringBefore('?').trimStart('/')
        var range: String? = null
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            if (line.startsWith("Range:", ignoreCase = true)) range = line.substringAfter(':').trim()
            if (line.startsWith("Cookie:", ignoreCase = true)) lastCookie = line.substringAfter(':').trim()
        }
        requests += path

        var resp = override(path) ?: File(root, path).let { f ->
            if (f.isFile) Response(200, f.readBytes(), if (path.endsWith(".m3u8")) "application/vnd.apple.mpegurl" else "video/mp2t")
            else Response(404, "no existe".toByteArray(), "text/plain")
        }
        if (range != null && resp.status == 200) {
            val spec = range.removePrefix("bytes=")
            val start = spec.substringBefore('-').toInt()
            val end = spec.substringAfter('-').toIntOrNull() ?: (resp.body.size - 1)
            resp = Response(206, resp.body.copyOfRange(start, minOf(end + 1, resp.body.size)), resp.contentType)
        }
        val head = listOfNotNull(
            "HTTP/1.1 ${resp.status} X",
            "Content-Type: ${resp.contentType}",
            resp.location?.let { "Location: $it" },
            "Content-Length: ${resp.body.size}",
            "Connection: close", "", ""
        ).joinToString(CRLF)
        runCatching {
            s.getOutputStream().apply { write(head.toByteArray()); write(resp.body); flush() }
        }
    }

    override fun close() = server.close()

    private companion object {
        val CRLF = String(charArrayOf(13.toChar(), 10.toChar()))
    }
}
