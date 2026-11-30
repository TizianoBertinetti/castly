package com.personal.castly.core.stream

import java.util.Locale

/** Datos de vinculación activos para mostrar QR, URL corta y PIN en el teléfono. */
data class PairingInfo(
    val ip: String,
    val port: Int,
    val baseUrl: String,
    val qrUrl: String,
    val pin: String
)

/** Ajuste visual del video dentro de la ventana del navegador receptor. */
enum class WebAspectFit(val wireValue: String, val label: String) {
    CONTAIN("contain", "Ajustar"),
    COVER("cover", "Llenar"),
    FILL("fill", "Estirar");

    companion object {
        fun fromWire(value: String?): WebAspectFit =
            entries.firstOrNull { it.wireValue == value } ?: CONTAIN
    }
}

enum class WebSubtitleSize(val wireValue: String, val label: String) {
    SMALL("small", "Chico"),
    MEDIUM("medium", "Normal"),
    LARGE("large", "Grande");

    companion object {
        fun fromWire(value: String?): WebSubtitleSize =
            entries.firstOrNull { it.wireValue == value } ?: MEDIUM
    }
}

enum class WebSubtitleColor(val wireValue: String, val label: String) {
    WHITE("white", "Blanco"),
    YELLOW("yellow", "Amarillo");

    companion object {
        fun fromWire(value: String?): WebSubtitleColor =
            entries.firstOrNull { it.wireValue == value } ?: WHITE
    }
}

enum class WebSubtitleBackground(val wireValue: String, val label: String) {
    DARK("dark", "Oscuro"),
    SOFT("soft", "Suave"),
    NONE("none", "Sin fondo");

    companion object {
        fun fromWire(value: String?): WebSubtitleBackground =
            entries.firstOrNull { it.wireValue == value } ?: DARK
    }
}

val WEB_PLAYBACK_RATES = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

/** Preferencias de reproducción y subtítulos exclusivas del receptor web. */
data class WebReceiverDisplayPrefs(
    val playbackRate: Float = 1.0f,
    val aspectFit: WebAspectFit = WebAspectFit.CONTAIN,
    val subtitleSize: WebSubtitleSize = WebSubtitleSize.MEDIUM,
    val subtitleColor: WebSubtitleColor = WebSubtitleColor.WHITE,
    val subtitleBackground: WebSubtitleBackground = WebSubtitleBackground.DARK
)

/** Navegador web actualmente vinculado en la red local. */
data class ConnectedWebReceiver(
    val deviceId: String,
    val name: String,
    val ip: String,
    val mseSupported: Boolean?,
    val connectedAtMs: Long,
    val nativeHlsSupported: Boolean? = null
)

/** Estado observable por la UI de Castly para el receptor web. */
data class WebReceiverState(
    val pairing: PairingInfo? = null,
    val connected: ConnectedWebReceiver? = null
)

/** Último estado de reproducción reportado por el navegador receptor (`POST /tv/state`). */
data class WebReceiverTelemetry(
    val state: String,
    val status: String = "OK",
    val positionMs: Long? = null,
    val durationMs: Long? = null,
    val volume: Int? = null,
    val muted: Boolean? = null,
    val trackUri: String? = null,
    val error: String? = null,
    val mseSupported: Boolean? = null,
    val nativeHlsSupported: Boolean? = null
)

/** Comandos enviados por Castly hacia el navegador receptor mediante long-poll (`/tv/poll`). */
sealed class WebReceiverCommand {
    abstract fun toJson(seq: Long): String

    data class Load(
        val url: String,
        val trackUri: String,
        val title: String,
        val mimeType: String,
        val mode: String,
        val seekable: Boolean,
        val durationMs: Long,
        val startOffsetMs: Long,
        val subtitlesUrl: String?,
        val isScreenMirror: Boolean,
        val hlsUrl: String? = null,
        val playbackRate: Float = 1.0f,
        val aspectFit: String = WebAspectFit.CONTAIN.wireValue,
        val subSize: String = WebSubtitleSize.MEDIUM.wireValue,
        val subColor: String = WebSubtitleColor.WHITE.wireValue,
        val subBg: String = WebSubtitleBackground.DARK.wireValue
    ) : WebReceiverCommand() {
        override fun toJson(seq: Long): String = WebReceiverJson.objectOf(
            "seq" to seq,
            "type" to "load",
            "url" to url,
            "trackUri" to trackUri,
            "title" to title,
            "mimeType" to mimeType,
            "mode" to mode,
            "seekable" to seekable,
            "durationMs" to durationMs,
            "startOffsetMs" to startOffsetMs,
            "subtitlesUrl" to subtitlesUrl,
            "isScreenMirror" to isScreenMirror,
            "hlsUrl" to hlsUrl,
            "playbackRate" to playbackRate,
            "aspectFit" to aspectFit,
            "subSize" to subSize,
            "subColor" to subColor,
            "subBg" to subBg
        )
    }

    data class SetRate(val rate: Float) : WebReceiverCommand() {
        override fun toJson(seq: Long): String = WebReceiverJson.objectOf(
            "seq" to seq,
            "type" to "rate",
            "rate" to rate
        )
    }

    data class SetDisplay(
        val aspectFit: String,
        val subSize: String,
        val subColor: String,
        val subBg: String
    ) : WebReceiverCommand() {
        override fun toJson(seq: Long): String = WebReceiverJson.objectOf(
            "seq" to seq,
            "type" to "display",
            "aspectFit" to aspectFit,
            "subSize" to subSize,
            "subColor" to subColor,
            "subBg" to subBg
        )
    }

    data object Play : WebReceiverCommand() {
        override fun toJson(seq: Long): String = WebReceiverJson.objectOf(
            "seq" to seq,
            "type" to "play"
        )
    }

    data object Pause : WebReceiverCommand() {
        override fun toJson(seq: Long): String = WebReceiverJson.objectOf(
            "seq" to seq,
            "type" to "pause"
        )
    }

    data class Seek(val positionMs: Long) : WebReceiverCommand() {
        override fun toJson(seq: Long): String = WebReceiverJson.objectOf(
            "seq" to seq,
            "type" to "seek",
            "positionMs" to positionMs
        )
    }

    data class Volume(val level: Int) : WebReceiverCommand() {
        override fun toJson(seq: Long): String = WebReceiverJson.objectOf(
            "seq" to seq,
            "type" to "volume",
            "level" to level
        )
    }

    data class Mute(val muted: Boolean) : WebReceiverCommand() {
        override fun toJson(seq: Long): String = WebReceiverJson.objectOf(
            "seq" to seq,
            "type" to "mute",
            "muted" to muted
        )
    }

    data object Stop : WebReceiverCommand() {
        override fun toJson(seq: Long): String = WebReceiverJson.objectOf(
            "seq" to seq,
            "type" to "stop"
        )
    }

    data class Disconnect(val reason: String) : WebReceiverCommand() {
        override fun toJson(seq: Long): String = WebReceiverJson.objectOf(
            "seq" to seq,
            "type" to "disconnect",
            "reason" to reason
        )
    }
}

/** Normaliza una dirección IP remota removiendo barra inicial y prefijo IPv4-en-IPv6. */
internal fun normalizeClientIp(raw: String?): String =
    raw.orEmpty().trim().removePrefix("/").removePrefix("::ffff:").lowercase(Locale.ROOT)

/** Genera un nombre legible en español para el navegador receptor a partir de su User-Agent. */
fun friendlyBrowserName(userAgent: String?): String {
    val ua = userAgent?.trim().orEmpty()
    if (ua.isEmpty()) return "Navegador web"
    val low = ua.lowercase(Locale.ROOT)

    when {
        "tizen" in low || ("samsung" in low && ("smart-tv" in low || "smarttv" in low || "tv" in low)) ->
            return "Navegador Samsung TV"
        "web0s" in low || "webos" in low || "netcast" in low ->
            return "Navegador LG TV"
        "silk/" in low || "aftb" in low || "aftm" in low || "aftt" in low || "afts" in low || "aftk" in low || "aftn" in low ->
            return "Fire TV · Silk"
        "android tv" in low || "googletv" in low || "bravia" in low || "mibox" in low || "tv bro" in low ->
            return "Navegador Android TV"
        "xbox" in low ->
            return "Navegador Xbox"
        "playstation" in low ->
            return "Navegador PlayStation"
    }

    val browser = when {
        "edg/" in low || "edge/" in low || "edga/" in low || "edgios/" in low -> "Edge"
        "opr/" in low || "opera" in low -> "Opera"
        "firefox/" in low || "fxios/" in low -> "Firefox"
        "chrome/" in low || "crios/" in low || "chromium/" in low -> "Chrome"
        "safari/" in low -> "Safari"
        else -> null
    }
    val os = when {
        "windows" in low -> "Windows"
        "iphone" in low -> "iPhone"
        "ipad" in low -> "iPad"
        "macintosh" in low || "mac os x" in low -> "Mac"
        "android" in low -> "Android"
        "cros" in low -> "Chromebook"
        "linux" in low -> "Linux"
        else -> null
    }

    return when {
        browser != null && os != null -> "$browser · $os"
        browser != null -> browser
        os != null -> "Navegador · $os"
        else -> "Navegador web"
    }
}

/**
 * Serializador y parser JSON mínimo en Kotlin puro (sin `org.json`, que en tests unitarios JVM de
 * Android es un stub vacío). Soporta objetos JSON planos con strings, números, booleanos y null.
 */
object WebReceiverJson {

    data class Raw(val json: String)

    fun escape(value: String): String = buildString(value.length + 8) {
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append(String.format(Locale.ROOT, "\\u%04x", ch.code))
                } else {
                    append(ch)
                }
            }
        }
    }

    fun quote(value: String): String = "\"${escape(value)}\""

    fun objectOf(vararg fields: Pair<String, Any?>): String = buildString {
        append('{')
        fields.forEachIndexed { index, (key, value) ->
            if (index > 0) append(',')
            append(quote(key)).append(':')
            when (value) {
                null -> append("null")
                is Raw -> append(value.json)
                is String -> append(quote(value))
                is Boolean -> append(if (value) "true" else "false")
                is Number -> append(value.toString())
                else -> append(quote(value.toString()))
            }
        }
        append('}')
    }

    fun arrayOfRaw(items: List<String>): Raw = Raw(items.joinToString(prefix = "[", postfix = "]", separator = ","))

    fun parseObject(json: String): Map<String, Any?> = Parser(json).parseRootObject() ?: emptyMap()

    fun Map<String, Any?>.str(key: String): String? = this[key] as? String

    fun Map<String, Any?>.long(key: String): Long? = when (val v = this[key]) {
        is Long -> v
        is Int -> v.toLong()
        is Double -> if (v.isFinite()) v.toLong() else null
        is Number -> v.toLong()
        else -> null
    }

    fun Map<String, Any?>.int(key: String): Int? = long(key)?.toInt()

    fun Map<String, Any?>.bool(key: String): Boolean? = this[key] as? Boolean

    private class Parser(private val src: String) {
        private var pos = 0

        fun parseRootObject(): Map<String, Any?>? {
            skipWhitespace()
            if (peek() != '{') return null
            pos++
            val result = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return result
            }
            while (pos < src.length) {
                skipWhitespace()
                val key = parseString() ?: return null
                skipWhitespace()
                if (peek() != ':') return null
                pos++
                skipWhitespace()
                val value = parseValue()
                if (value === INVALID) return null
                result[key] = value
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return result
                    }
                    else -> return null
                }
            }
            return null
        }

        private fun parseValue(): Any? {
            skipWhitespace()
            return when (peek()) {
                '"' -> parseString() ?: INVALID
                't' -> if (consumeLiteral("true")) true else INVALID
                'f' -> if (consumeLiteral("false")) false else INVALID
                'n' -> if (consumeLiteral("null")) null else INVALID
                '-', in '0'..'9' -> parseNumber() ?: INVALID
                '{' -> skipNested('{', '}')
                '[' -> skipNested('[', ']')
                else -> INVALID
            }
        }

        private fun parseString(): String? {
            if (peek() != '"') return null
            pos++
            val sb = StringBuilder()
            while (pos < src.length) {
                val c = src[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) return null
                        when (val esc = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) return null
                                val code = src.substring(pos, pos + 4).toIntOrNull(16) ?: return null
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> return null
                        }
                    }
                    else -> if (c.code < 0x20) return null else sb.append(c)
                }
            }
            return null
        }

        private fun parseNumber(): Number? {
            val start = pos
            if (peek() == '-') pos++
            if (pos >= src.length || src[pos] !in '0'..'9') return null
            while (pos < src.length && src[pos] in '0'..'9') pos++
            var isFloat = false
            if (peek() == '.') {
                isFloat = true
                pos++
                if (pos >= src.length || src[pos] !in '0'..'9') return null
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            if (peek() == 'e' || peek() == 'E') {
                isFloat = true
                pos++
                if (peek() == '+' || peek() == '-') pos++
                if (pos >= src.length || src[pos] !in '0'..'9') return null
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            val token = src.substring(start, pos)
            return if (isFloat) token.toDoubleOrNull() else token.toLongOrNull() ?: token.toDoubleOrNull()
        }

        private fun skipNested(open: Char, close: Char): Any? {
            if (peek() != open) return INVALID
            pos++
            var depth = 1
            var inString = false
            var escaped = false
            while (pos < src.length && depth > 0) {
                val c = src[pos++]
                if (inString) {
                    if (escaped) {
                        escaped = false
                    } else if (c == '\\') {
                        escaped = true
                    } else if (c == '"') {
                        inString = false
                    }
                } else {
                    when (c) {
                        '"' -> inString = true
                        open -> depth++
                        close -> depth--
                    }
                }
            }
            return if (depth == 0) null else INVALID
        }

        private fun consumeLiteral(lit: String): Boolean {
            if (!src.regionMatches(pos, lit, 0, lit.length)) return false
            pos += lit.length
            return true
        }

        private fun skipWhitespace() {
            while (pos < src.length && src[pos] in " \t\r\n") pos++
        }

        private fun peek(): Char? = if (pos < src.length) src[pos] else null

        private object INVALID
    }
}
