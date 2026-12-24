package com.personal.castly.cast

import com.personal.castly.cast.CastV2Protocol.CastJson.asList
import com.personal.castly.cast.CastV2Protocol.CastJson.asObj
import com.personal.castly.cast.CastV2Protocol.CastJson.bool
import com.personal.castly.cast.CastV2Protocol.CastJson.double
import com.personal.castly.cast.CastV2Protocol.CastJson.long
import com.personal.castly.cast.CastV2Protocol.CastJson.str
import com.personal.castly.core.stream.readableLanguageLabel
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.math.roundToInt

/**
 * Codec puro JVM para el protocolo Google Cast V2 (TLS sobre puerto `8009`): framing binario de 4
 * bytes, serialización Protobuf de `CastMessage`, parser/serializador JSON propio sin `org.json` y
 * builders para los namespaces de conexión, heartbeat, receiver (`CC1AD845`) y media.
 */
object CastV2Protocol {

    const val DEFAULT_PORT = 8009
    const val DEFAULT_MEDIA_RECEIVER_APP_ID = "CC1AD845"
    const val RECEIVER_ID = "receiver-0"

    const val NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
    const val NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
    const val NS_RECEIVER = "urn:x-cast:com.google.cast.receiver"
    const val NS_MEDIA = "urn:x-cast:com.google.cast.media"

    const val CAST_DEVICE_ID_PREFIX = "chromecast:"
    const val CAST_LOCATION_SCHEME = "cast://"
    const val MAX_FRAME_BYTES = 256 * 1024

    const val PAYLOAD_STRING = 0
    const val PAYLOAD_BINARY = 1

    data class CastMessage(
        val sourceId: String,
        val destinationId: String,
        val namespace: String,
        val payloadUtf8: String? = null,
        val payloadBinary: ByteArray? = null,
        val payloadType: Int = if (payloadBinary != null) PAYLOAD_BINARY else PAYLOAD_STRING,
        val protocolVersion: Int = 0
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CastMessage) return false
            return sourceId == other.sourceId &&
                destinationId == other.destinationId &&
                namespace == other.namespace &&
                payloadUtf8 == other.payloadUtf8 &&
                (payloadBinary contentEquals other.payloadBinary) &&
                payloadType == other.payloadType &&
                protocolVersion == other.protocolVersion
        }

        override fun hashCode(): Int {
            var r = sourceId.hashCode()
            r = 31 * r + destinationId.hashCode()
            r = 31 * r + namespace.hashCode()
            r = 31 * r + (payloadUtf8?.hashCode() ?: 0)
            r = 31 * r + (payloadBinary?.contentHashCode() ?: 0)
            r = 31 * r + payloadType
            r = 31 * r + protocolVersion
            return r
        }
    }

    data class CastReceiverStatus(
        val volumeLevel: Int?,
        val muted: Boolean?,
        val appId: String?,
        val sessionId: String?,
        val transportId: String?
    )

    data class CastMediaStatus(
        val mediaSessionId: Long?,
        val playerState: String,
        val idleReason: String?,
        val currentTimeMs: Long?,
        val durationMs: Long?,
        val contentId: String?
    )

    data class CastEndpoint(
        val host: String,
        val port: Int,
        val deviceId: String,
        val friendlyName: String,
        val modelName: String
    )

    // ── Protobuf CastMessage ────────────────────────────────────────────────

    fun encode(msg: CastMessage): ByteArray {
        val out = ByteArrayOutputStream(128)
        // Proto2 required fields (1 y 5): deben escribirse siempre incluso cuando valen 0
        out.write(0x08)
        writeVarint(out, msg.protocolVersion.toLong())
        writeStringField(out, 2, msg.sourceId)
        writeStringField(out, 3, msg.destinationId)
        writeStringField(out, 4, msg.namespace)
        out.write(0x28)
        writeVarint(out, msg.payloadType.toLong())
        if (msg.payloadType == PAYLOAD_BINARY) {
            writeBytesField(out, 7, msg.payloadBinary ?: ByteArray(0))
        } else {
            writeStringField(out, 6, msg.payloadUtf8 ?: "")
        }
        return out.toByteArray()
    }

    fun decode(data: ByteArray): CastMessage {
        var protocolVersion = 0
        var sourceId = ""
        var destinationId = ""
        var namespace = ""
        var payloadType = PAYLOAD_STRING
        var payloadUtf8: String? = null
        var payloadBinary: ByteArray? = null

        var pos = 0
        fun readVarint(): Long {
            var value = 0L
            var shift = 0
            while (pos < data.size) {
                val b = data[pos++].toInt() and 0xFF
                value = value or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return value
                shift += 7
                if (shift > 63) throw IOException("Varint CastV2 demasiado largo")
            }
            throw EOFException("CastMessage truncado dentro de varint")
        }

        fun readBytes(): ByteArray {
            val lenLong = readVarint()
            if (lenLong < 0L || lenLong > data.size - pos) {
                throw IOException("Largo de campo CastV2 inválido: $lenLong")
            }
            val len = lenLong.toInt()
            val slice = data.copyOfRange(pos, pos + len)
            pos += len
            return slice
        }

        while (pos < data.size) {
            val tag = readVarint().toInt()
            val field = tag ushr 3
            val wire = tag and 0x07
            when (field) {
                1 -> protocolVersion = readVarint().toInt()
                2 -> sourceId = String(readBytes(), Charsets.UTF_8)
                3 -> destinationId = String(readBytes(), Charsets.UTF_8)
                4 -> namespace = String(readBytes(), Charsets.UTF_8)
                5 -> payloadType = readVarint().toInt()
                6 -> payloadUtf8 = String(readBytes(), Charsets.UTF_8)
                7 -> payloadBinary = readBytes()
                else -> when (wire) {
                    0 -> readVarint()
                    1 -> {
                        if (pos + 8 > data.size) throw EOFException("Campo fixed64 truncado")
                        pos += 8
                    }
                    2 -> readBytes()
                    5 -> {
                        if (pos + 4 > data.size) throw EOFException("Campo fixed32 truncado")
                        pos += 4
                    }
                    else -> throw IOException("Wire type CastV2 desconocido: $wire")
                }
            }
        }
        return CastMessage(
            sourceId = sourceId,
            destinationId = destinationId,
            namespace = namespace,
            payloadUtf8 = payloadUtf8,
            payloadBinary = payloadBinary,
            payloadType = payloadType,
            protocolVersion = protocolVersion
        )
    }

    fun writeFramed(out: OutputStream, msg: CastMessage) {
        val payload = encode(msg)
        if (payload.size > MAX_FRAME_BYTES) {
            throw IOException("Mensaje CastV2 excede máximo ($MAX_FRAME_BYTES bytes): ${payload.size}")
        }
        val len = payload.size
        val header = byteArrayOf(
            ((len ushr 24) and 0xFF).toByte(),
            ((len ushr 16) and 0xFF).toByte(),
            ((len ushr 8) and 0xFF).toByte(),
            (len and 0xFF).toByte()
        )
        out.write(header)
        out.write(payload)
        out.flush()
    }

    fun readFramed(input: InputStream): CastMessage? {
        val first = input.read()
        if (first < 0) return null
        val lenBuf = ByteArray(4)
        lenBuf[0] = first.toByte()
        var readLen = 1
        while (readLen < 4) {
            val n = input.read(lenBuf, readLen, 4 - readLen)
            if (n < 0) throw EOFException("Trama CastV2 truncada en header")
            readLen += n
        }
        val len = ((lenBuf[0].toInt() and 0xFF) shl 24) or
            ((lenBuf[1].toInt() and 0xFF) shl 16) or
            ((lenBuf[2].toInt() and 0xFF) shl 8) or
            (lenBuf[3].toInt() and 0xFF)
        if (len <= 0 || len > MAX_FRAME_BYTES) {
            throw IOException("Tamaño de trama CastV2 inválido: $len")
        }
        val buf = ByteArray(len)
        var offset = 0
        while (offset < len) {
            val n = input.read(buf, offset, len - offset)
            if (n < 0) throw EOFException("Trama CastV2 truncada ($offset/$len)")
            offset += n
        }
        return decode(buf)
    }

    private fun writeStringField(out: ByteArrayOutputStream, fieldNumber: Int, value: String) {
        writeBytesField(out, fieldNumber, value.toByteArray(Charsets.UTF_8))
    }

    private fun writeBytesField(out: ByteArrayOutputStream, fieldNumber: Int, bytes: ByteArray) {
        writeVarint(out, ((fieldNumber shl 3) or 2).toLong())
        writeVarint(out, bytes.size.toLong())
        out.write(bytes)
    }

    private fun writeVarint(out: ByteArrayOutputStream, raw: Long) {
        var v = raw
        while ((v and 0x7FL.inv()) != 0L) {
            out.write(((v.toInt() and 0x7F) or 0x80))
            v = v ushr 7
        }
        out.write(v.toInt() and 0x7F)
    }

    // ── Builders JSON ───────────────────────────────────────────────────────

    /**
     * CONNECT con `origin`, `userAgent` y `senderInfo`, como los senders conocidos (pychromecast, SDK de
     * Chrome). Algunos receptores basados en Android TV / Google TV ignoran a un sender que se presenta con
     * un CONNECT pelado.
     */
    fun connectJson(): String = CastJson.encode(
        linkedMapOf(
            "type" to "CONNECT",
            "origin" to emptyMap<String, Any?>(),
            "userAgent" to "Castly",
            "senderInfo" to linkedMapOf(
                "sdkType" to 2,
                "version" to "15.605.1.3",
                "browserVersion" to "44.0.2403.30",
                "platform" to 4,
                "systemVersion" to "Android",
                "connectionType" to 1
            )
        )
    )

    fun closeJson(): String = CastJson.encode(mapOf("type" to "CLOSE"))

    fun pingJson(): String = CastJson.encode(mapOf("type" to "PING"))

    fun pongJson(): String = CastJson.encode(mapOf("type" to "PONG"))

    fun getStatusJson(requestId: Int): String = CastJson.encode(
        mapOf("type" to "GET_STATUS", "requestId" to requestId)
    )

    fun launchJson(requestId: Int, appId: String = DEFAULT_MEDIA_RECEIVER_APP_ID): String = CastJson.encode(
        mapOf("type" to "LAUNCH", "appId" to appId, "requestId" to requestId)
    )

    fun stopAppJson(requestId: Int, sessionId: String): String = CastJson.encode(
        mapOf("type" to "STOP", "sessionId" to sessionId, "requestId" to requestId)
    )

    fun setVolumeJson(requestId: Int, level0To100: Int): String = CastJson.encode(
        mapOf(
            "type" to "SET_VOLUME",
            "volume" to mapOf("level" to (level0To100.coerceIn(0, 100) / 100.0)),
            "requestId" to requestId
        )
    )

    fun setMuteJson(requestId: Int, muted: Boolean): String = CastJson.encode(
        mapOf(
            "type" to "SET_VOLUME",
            "volume" to mapOf("muted" to muted),
            "requestId" to requestId
        )
    )

    fun playJson(requestId: Int, mediaSessionId: Long): String = CastJson.encode(
        mapOf("type" to "PLAY", "mediaSessionId" to mediaSessionId, "requestId" to requestId)
    )

    fun pauseJson(requestId: Int, mediaSessionId: Long): String = CastJson.encode(
        mapOf("type" to "PAUSE", "mediaSessionId" to mediaSessionId, "requestId" to requestId)
    )

    fun seekJson(requestId: Int, mediaSessionId: Long, positionMs: Long): String = CastJson.encode(
        mapOf(
            "type" to "SEEK",
            "mediaSessionId" to mediaSessionId,
            "currentTime" to (positionMs.coerceAtLeast(0L) / 1000.0),
            "requestId" to requestId
        )
    )

    private val LANGUAGE_CODE = Regex("""[a-zA-Z]{2,3}(-[a-zA-Z0-9]+)*""")

    fun loadJson(
        requestId: Int,
        contentUrl: String,
        contentType: String,
        title: String,
        isLive: Boolean,
        startTimeSec: Double = 0.0,
        hlsSegmentFormat: String? = null,
        subtitlesVttUrl: String? = null,
        subtitlesLanguage: String? = null
    ): String {
        val media = linkedMapOf<String, Any?>(
            "contentId" to contentUrl,
            "contentType" to contentType,
            "streamType" to if (isLive) "LIVE" else "BUFFERED",
            "metadata" to mapOf("metadataType" to 0, "title" to title)
        )
        if (hlsSegmentFormat != null) {
            media["hlsSegmentFormat"] = hlsSegmentFormat
            media["hlsVideoSegmentFormat"] = if (hlsSegmentFormat == "fmp4") "fmp4" else "mpeg2_ts"
        }
        if (subtitlesVttUrl != null) {
            // El TV exige un código de idioma; a veces solo se sabe el nombre ("Español")
            val language = subtitlesLanguage?.takeIf { LANGUAGE_CODE.matches(it) } ?: "es"
            media["tracks"] = listOf(
                mapOf(
                    "trackId" to 1,
                    "type" to "TEXT",
                    "subtype" to "SUBTITLES",
                    "trackContentId" to subtitlesVttUrl,
                    "trackContentType" to "text/vtt",
                    "name" to (readableLanguageLabel(language) ?: "Subtítulos"),
                    "language" to language
                )
            )
            media["textTrackStyle"] = mapOf(
                "foregroundColor" to "#FFFFFFFF",
                "backgroundColor" to "#000000B0",
                "edgeType" to "DROP_SHADOW",
                "edgeColor" to "#000000CC",
                "fontScale" to 1.05
            )
        }
        val payload = linkedMapOf<String, Any?>(
            "type" to "LOAD",
            "requestId" to requestId,
            "autoplay" to true,
            "media" to media
        )
        if (!isLive && startTimeSec > 0.0) {
            payload["currentTime"] = startTimeSec
        }
        if (subtitlesVttUrl != null) {
            payload["activeTrackIds"] = listOf(1)
        }
        return CastJson.encode(payload)
    }

    // ── Parsers de estado ───────────────────────────────────────────────────

    fun parseReceiverStatus(
        root: Map<String, Any?>,
        preferredAppId: String = DEFAULT_MEDIA_RECEIVER_APP_ID
    ): CastReceiverStatus? {
        val status = root["status"].asObj() ?: return null
        val volume = status["volume"].asObj()
        val level = volume?.double("level")?.let { (it * 100.0).roundToInt().coerceIn(0, 100) }
        val muted = volume?.bool("muted")
        val apps = status["applications"].asList()?.mapNotNull { it.asObj() }.orEmpty()
        val picked = apps.firstOrNull { it.str("appId") == preferredAppId } ?: apps.firstOrNull()
        return CastReceiverStatus(
            volumeLevel = level,
            muted = muted,
            appId = picked?.str("appId"),
            sessionId = picked?.str("sessionId"),
            transportId = picked?.str("transportId")
        )
    }

    fun parseMediaStatus(root: Map<String, Any?>): CastMediaStatus? {
        val list = root["status"].asList() ?: return null
        val entry = list.firstOrNull()?.asObj()
            ?: return CastMediaStatus(
                mediaSessionId = null,
                playerState = "IDLE",
                idleReason = null,
                currentTimeMs = null,
                durationMs = null,
                contentId = null
            )
        val media = entry["media"].asObj()
        return CastMediaStatus(
            mediaSessionId = entry.long("mediaSessionId"),
            playerState = entry.str("playerState")?.uppercase() ?: "IDLE",
            idleReason = entry.str("idleReason"),
            currentTimeMs = entry.double("currentTime")?.let { (it * 1000.0).toLong().coerceAtLeast(0L) },
            durationMs = media?.double("duration")?.let { (it * 1000.0).toLong().coerceAtLeast(0L) },
            contentId = media?.str("contentId")
        )
    }

    fun toTransportInfo(media: CastMediaStatus?): DlnaController.TransportInfo {
        if (media == null) return DlnaController.TransportInfo("STOPPED", "OK")
        val mapped = when (media.playerState) {
            "PLAYING" -> "PLAYING"
            "PAUSED" -> "PAUSED_PLAYBACK"
            "BUFFERING", "LOADING" -> "TRANSITIONING"
            else -> "STOPPED"
        }
        val status = if (mapped == "STOPPED" && media.idleReason.equals("ERROR", ignoreCase = true)) {
            "ERROR_OCCURRED"
        } else {
            "OK"
        }
        return DlnaController.TransportInfo(state = mapped, status = status)
    }

    // ── Endpoints cast:// y validación de red local ─────────────────────────

    fun buildLocationUrl(
        host: String,
        port: Int,
        deviceId: String,
        friendlyName: String,
        modelName: String
    ): String {
        val enc = { s: String -> URLEncoder.encode(s, Charsets.UTF_8.name()) }
        val normalizedHost = if (':' in host && !host.startsWith("[")) "[$host]" else host
        return "cast://$normalizedHost:$port?id=${enc(deviceId)}&fn=${enc(friendlyName)}&md=${enc(modelName)}"
    }

    fun parseLocationUrl(locationUrl: String): CastEndpoint? {
        if (!locationUrl.startsWith(CAST_LOCATION_SCHEME, ignoreCase = true)) return null
        val uri = runCatching { URI(locationUrl) }.getOrNull() ?: return null
        val host = uri.host?.trim('[', ']')?.takeIf { isLocalCastHost(it) } ?: return null
        val port = uri.port.takeIf { it in 1..65535 } ?: DEFAULT_PORT
        val params = uri.rawQuery.orEmpty()
            .split('&')
            .mapNotNull { part ->
                val eq = part.indexOf('=')
                if (eq <= 0) null
                else {
                    val k = part.substring(0, eq)
                    val v = runCatching { URLDecoder.decode(part.substring(eq + 1), Charsets.UTF_8.name()) }.getOrDefault("")
                    k to v
                }
            }.toMap()
        val deviceId = params["id"]?.takeIf { it.isNotBlank() } ?: "$host:$port"
        val friendlyName = params["fn"]?.takeIf { it.isNotBlank() } ?: "Chromecast ($host)"
        val modelName = params["md"].orEmpty()
        return CastEndpoint(host, port, deviceId, friendlyName, modelName)
    }

    /** Acepta solo IPs locales de LAN o loopback; rechaza IPs públicas y hostnames arbitrarios. */
    fun isLocalCastHost(host: String): Boolean {
        val clean = host.trim().trim('[', ']').substringBefore('%')
        if (clean.isEmpty()) return false
        val ipv4 = parseIpv4(clean)
        if (ipv4 != null) {
            val (a, b, _, _) = ipv4
            return a == 127 ||
                a == 10 ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 169 && b == 254)
        }
        val lower = clean.lowercase()
        if (':' !in lower) return false
        if (lower == "::1" || lower == "0:0:0:0:0:0:0:1") return true
        if (lower.startsWith("fe80:") || lower.startsWith("fc") || lower.startsWith("fd")) return true
        return false
    }

    private fun parseIpv4(ip: String): IntArray? {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for (i in 0..3) {
            val v = parts[i].toIntOrNull() ?: return null
            if (v !in 0..255) return null
            octets[i] = v
        }
        return octets
    }

    private operator fun IntArray.component1() = this[0]
    private operator fun IntArray.component2() = this[1]
    private operator fun IntArray.component3() = this[2]
    private operator fun IntArray.component4() = this[3]

    // ── JSON puro JVM (objetos, listas y escapes Unicode) ───────────────────

    object CastJson {

        private const val MAX_DEPTH = 32

        fun Any?.asObj(): Map<String, Any?>? {
            @Suppress("UNCHECKED_CAST")
            return this as? Map<String, Any?>
        }

        fun Any?.asList(): List<Any?>? = this as? List<Any?>

        fun Map<String, Any?>.str(key: String): String? = this[key] as? String

        fun Map<String, Any?>.long(key: String): Long? = (this[key] as? Number)?.toLong()

        fun Map<String, Any?>.int(key: String): Int? = long(key)?.toInt()

        fun Map<String, Any?>.double(key: String): Double? = (this[key] as? Number)?.toDouble()

        fun Map<String, Any?>.bool(key: String): Boolean? = this[key] as? Boolean

        fun parseObject(json: String): Map<String, Any?>? = parse(json).asObj()

        fun parse(json: String): Any? = runCatching {
            val parser = Parser(json)
            val result = parser.parseValue(0)
            parser.skipWhitespace()
            if (parser.hasMore()) null else result
        }.getOrNull()

        fun encode(value: Any?): String = buildString(64) {
            appendValue(value, 0)
        }

        private fun StringBuilder.appendValue(value: Any?, depth: Int) {
            if (depth > MAX_DEPTH) error("Profundidad JSON excedida")
            when (value) {
                null -> append("null")
                is Boolean -> append(if (value) "true" else "false")
                is Int, is Long -> append(value.toString())
                is Float -> append(if (value.isFinite()) value.toString() else "0.0")
                is Double -> append(if (value.isFinite()) value.toString() else "0.0")
                is Number -> append(value.toString())
                is String -> appendString(value)
                is Map<*, *> -> {
                    append('{')
                    var first = true
                    for ((k, v) in value) {
                        if (k !is String) continue
                        if (!first) append(',')
                        first = false
                        appendString(k)
                        append(':')
                        appendValue(v, depth + 1)
                    }
                    append('}')
                }
                is Iterable<*> -> {
                    append('[')
                    var first = true
                    for (item in value) {
                        if (!first) append(',')
                        first = false
                        appendValue(item, depth + 1)
                    }
                    append(']')
                }
                else -> appendString(value.toString())
            }
        }

        private fun StringBuilder.appendString(s: String) {
            append('"')
            for (ch in s) {
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\b' -> append("\\b")
                    '\u000C' -> append("\\f")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (ch.code < 0x20) {
                        append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        append(ch)
                    }
                }
            }
            append('"')
        }

        private class Parser(private val src: String) {
            private var pos = 0

            fun hasMore(): Boolean = pos < src.length

            fun skipWhitespace() {
                while (pos < src.length && src[pos].isWhitespace()) pos++
            }

            fun parseValue(depth: Int): Any? {
                if (depth > MAX_DEPTH) return null
                skipWhitespace()
                return when (peek()) {
                    '{' -> parseObject(depth + 1)
                    '[' -> parseArray(depth + 1)
                    '"' -> parseString()
                    't' -> if (consume("true")) true else null
                    'f' -> if (consume("false")) false else null
                    'n' -> { consume("null"); null }
                    '-', in '0'..'9' -> parseNumber()
                    else -> throw IllegalArgumentException("Token JSON inesperado en $pos")
                }
            }

            private fun parseObject(depth: Int): Map<String, Any?> {
                pos++ // '{'
                val map = LinkedHashMap<String, Any?>()
                skipWhitespace()
                if (peek() == '}') {
                    pos++
                    return map
                }
                while (pos < src.length) {
                    skipWhitespace()
                    val key = parseString()
                    skipWhitespace()
                    if (peek() != ':') throw IllegalArgumentException("Se esperaba ':' en $pos")
                    pos++
                    val value = parseValue(depth)
                    map[key] = value
                    skipWhitespace()
                    when (peek()) {
                        ',' -> pos++
                        '}' -> {
                            pos++
                            return map
                        }
                        else -> throw IllegalArgumentException("Se esperaba ',' o '}' en $pos")
                    }
                }
                throw IllegalArgumentException("Objeto JSON sin cerrar")
            }

            private fun parseArray(depth: Int): List<Any?> {
                pos++ // '['
                val list = ArrayList<Any?>()
                skipWhitespace()
                if (peek() == ']') {
                    pos++
                    return list
                }
                while (pos < src.length) {
                    list.add(parseValue(depth))
                    skipWhitespace()
                    when (peek()) {
                        ',' -> pos++
                        ']' -> {
                            pos++
                            return list
                        }
                        else -> throw IllegalArgumentException("Se esperaba ',' o ']' en $pos")
                    }
                }
                throw IllegalArgumentException("Array JSON sin cerrar")
            }

            private fun parseString(): String {
                if (peek() != '"') throw IllegalArgumentException("Se esperaba '\"' en $pos")
                pos++
                val sb = StringBuilder()
                while (pos < src.length) {
                    val ch = src[pos++]
                    when (ch) {
                        '"' -> return sb.toString()
                        '\\' -> {
                            if (pos >= src.length) throw IllegalArgumentException("Escape JSON incompleto")
                            when (val esc = src[pos++]) {
                                '"', '\\', '/' -> sb.append(esc)
                                'b' -> sb.append('\b')
                                'f' -> sb.append('\u000C')
                                'n' -> sb.append('\n')
                                'r' -> sb.append('\r')
                                't' -> sb.append('\t')
                                'u' -> {
                                    if (pos + 4 > src.length) throw IllegalArgumentException("Escape unicode incompleto")
                                    val code = src.substring(pos, pos + 4).toInt(16)
                                    pos += 4
                                    sb.append(code.toChar())
                                }
                                else -> throw IllegalArgumentException("Escape JSON inválido: \\$esc")
                            }
                        }
                        else -> sb.append(ch)
                    }
                }
                throw IllegalArgumentException("String JSON sin cerrar")
            }

            private fun parseNumber(): Number {
                val start = pos
                if (peek() == '-') pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
                var isFloat = false
                if (peek() == '.') {
                    isFloat = true
                    pos++
                    while (pos < src.length && src[pos] in '0'..'9') pos++
                }
                if (peek() == 'e' || peek() == 'E') {
                    isFloat = true
                    pos++
                    if (peek() == '+' || peek() == '-') pos++
                    while (pos < src.length && src[pos] in '0'..'9') pos++
                }
                val raw = src.substring(start, pos)
                return if (isFloat) raw.toDouble() else (raw.toLongOrNull() ?: raw.toDouble())
            }

            private fun consume(literal: String): Boolean {
                if (!src.startsWith(literal, pos)) return false
                pos += literal.length
                return true
            }

            private fun peek(): Char? = if (pos < src.length) src[pos] else null
        }
    }
}
