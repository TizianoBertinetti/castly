package com.personal.castly.cast

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey

/**
 * Protocolo **Android TV Remote v2** (el del control remoto de la app Google TV): emparejamiento en el
 * puerto `6467` y control en el `6466`, ambos TLS con certificado de cliente. Los mensajes son protobuf
 * con un prefijo varint de largo; acá hay un codificador mínimo propio (sin dependencia de protobuf),
 * igual que [CastV2Protocol]. Todo es JVM puro para poder testearlo contra un TV falso.
 *
 * Números de campo tomados de los `.proto` públicos del protocolo (`pairingmessage.proto` y
 * `remotemessage.proto`, ver `tronikos/androidtvremote2`).
 */
object AndroidTvRemoteProtocol {

    const val REMOTE_PORT = 6466
    const val PAIRING_PORT = 6467
    const val STATUS_OK = 200
    const val STATUS_BAD_SECRET = 402
    const val SERVICE_NAME = "atvremote"
    private const val PROTOCOL_VERSION = 2
    private const val ENCODING_HEXADECIMAL = 3
    private const val SYMBOL_LENGTH = 6
    private const val ROLE_INPUT = 1
    private const val MAX_FRAME_BYTES = 64 * 1024

    /** Funciones que anunciamos al TV: PING | KEY | POWER | VOLUME | APP_LINK (sin teclado IME ni voz). */
    const val FEATURES = 1 or 2 or 32 or 64 or 512

    /** Dirección de una tecla: `SHORT` es una pulsación completa (bajar + soltar). */
    const val DIRECTION_SHORT = 3

    // ── Protobuf mínimo ─────────────────────────────────────────────────────

    /** Un mensaje protobuf ya leído: por número de campo, valores varint (`Long`) o bytes (`ByteArray`). */
    class Proto(private val fields: Map<Int, List<Any>>) {
        fun has(field: Int): Boolean = fields.containsKey(field)
        fun long(field: Int): Long? = fields[field]?.firstOrNull { it is Long } as Long?
        fun int(field: Int): Int? = long(field)?.toInt()
        fun bytes(field: Int): ByteArray? = fields[field]?.firstOrNull { it is ByteArray } as ByteArray?
        fun message(field: Int): Proto? = bytes(field)?.let { decode(it) }
        fun string(field: Int): String? = bytes(field)?.toString(Charsets.UTF_8)
    }

    class ProtoWriter {
        private val out = ByteArrayOutputStream()
        fun varint(field: Int, value: Long) = apply {
            writeVarint(out, (field shl 3).toLong())
            writeVarint(out, value)
        }
        fun bytes(field: Int, value: ByteArray) = apply {
            writeVarint(out, ((field shl 3) or 2).toLong())
            writeVarint(out, value.size.toLong())
            out.write(value)
        }
        fun string(field: Int, value: String) = bytes(field, value.toByteArray(Charsets.UTF_8))
        fun message(field: Int, value: ProtoWriter) = bytes(field, value.toByteArray())
        fun toByteArray(): ByteArray = out.toByteArray()
    }

    fun decode(data: ByteArray): Proto {
        val fields = LinkedHashMap<Int, MutableList<Any>>()
        var pos = 0
        fun readVarint(): Long {
            var shift = 0
            var result = 0L
            while (pos < data.size) {
                val b = data[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
                if (shift > 63) throw IOException("Varint demasiado largo")
            }
            throw EOFException("Mensaje truncado dentro de un varint")
        }
        while (pos < data.size) {
            val tag = readVarint()
            val field = (tag ushr 3).toInt()
            when ((tag and 7).toInt()) {
                0 -> fields.getOrPut(field) { mutableListOf() }.add(readVarint())
                2 -> {
                    val len = readVarint()
                    if (len < 0 || len > data.size - pos) throw EOFException("Campo $field truncado")
                    fields.getOrPut(field) { mutableListOf() }.add(data.copyOfRange(pos, pos + len.toInt()))
                    pos += len.toInt()
                }
                1 -> pos += 8
                5 -> pos += 4
                else -> throw IOException("Tipo de campo protobuf no soportado en el campo $field")
            }
            if (pos > data.size) throw EOFException("Mensaje truncado")
        }
        return Proto(fields)
    }

    private fun writeVarint(out: OutputStream, raw: Long) {
        var v = raw
        while ((v and 0x7FL.inv()) != 0L) {
            out.write(((v.toInt() and 0x7F) or 0x80))
            v = v ushr 7
        }
        out.write(v.toInt() and 0x7F)
    }

    fun writeFramed(out: OutputStream, payload: ByteArray) {
        val buf = ByteArrayOutputStream(payload.size + 4)
        writeVarint(buf, payload.size.toLong())
        buf.write(payload)
        out.write(buf.toByteArray())
        out.flush()
    }

    /** Lee un mensaje con prefijo varint de largo; `null` si el otro lado cerró limpio. */
    fun readFramed(input: InputStream): ByteArray? {
        var shift = 0
        var len = 0L
        while (true) {
            val b = input.read()
            if (b < 0) {
                if (shift == 0) return null
                throw EOFException("Conexión cortada en el largo del mensaje")
            }
            len = len or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) break
            shift += 7
            if (shift > 28) throw IOException("Largo de mensaje inválido")
        }
        if (len > MAX_FRAME_BYTES) throw IOException("Mensaje del TV demasiado grande: $len bytes")
        val buf = ByteArray(len.toInt())
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw EOFException("Mensaje del TV truncado ($off/${buf.size})")
            off += n
        }
        return buf
    }

    // ── Emparejamiento (puerto 6467) ────────────────────────────────────────

    private fun pairingOuter(build: ProtoWriter.() -> Unit): ByteArray = ProtoWriter()
        .varint(1, PROTOCOL_VERSION.toLong())
        .varint(2, STATUS_OK.toLong())
        .apply(build)
        .toByteArray()

    private fun hexEncoding() = ProtoWriter()
        .varint(1, ENCODING_HEXADECIMAL.toLong())
        .varint(2, SYMBOL_LENGTH.toLong())

    fun pairingRequest(clientName: String): ByteArray = pairingOuter {
        message(10, ProtoWriter().string(1, SERVICE_NAME).string(2, clientName))
    }

    fun pairingOptions(): ByteArray = pairingOuter {
        message(20, ProtoWriter().message(1, hexEncoding()).varint(3, ROLE_INPUT.toLong()))
    }

    fun pairingConfiguration(): ByteArray = pairingOuter {
        message(30, ProtoWriter().message(1, hexEncoding()).varint(2, ROLE_INPUT.toLong()))
    }

    fun pairingSecret(secret: ByteArray): ByteArray = pairingOuter {
        message(40, ProtoWriter().bytes(1, secret))
    }

    /** Respuesta del TV durante el emparejamiento: su estado y qué paso confirma. */
    data class PairingReply(val status: Int, val step: Int?) {
        val ok: Boolean get() = status == STATUS_OK
    }

    fun parsePairingReply(data: ByteArray): PairingReply {
        val msg = decode(data)
        val step = listOf(11, 20, 30, 31, 41).firstOrNull { msg.has(it) }
        return PairingReply(status = msg.int(2) ?: 0, step = step)
    }

    /** Normaliza lo que escribe el usuario: sin espacios, en mayúsculas; `null` si no son 6 hex. */
    fun normalizeCode(raw: String): String? {
        val code = raw.filterNot { it.isWhitespace() || it == '-' }.uppercase()
        return code.takeIf { it.length == SYMBOL_LENGTH && it.all { c -> c in '0'..'9' || c in 'A'..'F' } }
    }

    /**
     * El secreto que prueba que vimos el código del TV: SHA-256 de módulo y exponente del cliente y del
     * TV más los bytes del código sin el primero. El primer byte del código es un control: tiene que
     * coincidir con el primer byte del hash. Devuelve `null` si el código no es válido o no coincide
     * (código mal tipeado), así no se lo mandamos al TV.
     */
    fun computeSecret(client: RSAPublicKey, server: RSAPublicKey, rawCode: String): ByteArray? {
        val code = normalizeCode(rawCode) ?: return null
        val codeBytes = code.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").apply {
            update(unsignedBytes(client.modulus))
            update(unsignedBytes(client.publicExponent))
            update(unsignedBytes(server.modulus))
            update(unsignedBytes(server.publicExponent))
            update(codeBytes, 1, codeBytes.size - 1)
        }.digest()
        return digest.takeIf { it[0] == codeBytes[0] }
    }

    /** Magnitud sin el byte de signo que agrega `BigInteger.toByteArray()`. */
    internal fun unsignedBytes(n: BigInteger): ByteArray {
        val raw = n.toByteArray()
        return if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
    }

    // ── Control (puerto 6466) ───────────────────────────────────────────────

    fun remoteConfigure(model: String, vendor: String, appVersion: String, packageName: String): ByteArray =
        ProtoWriter().message(
            1,
            ProtoWriter()
                .varint(1, FEATURES.toLong())
                .message(
                    2,
                    ProtoWriter()
                        .string(1, model)
                        .string(2, vendor)
                        .varint(3, 1)
                        .string(4, "1")
                        .string(5, packageName)
                        .string(6, appVersion)
                )
        ).toByteArray()

    fun remoteSetActive(): ByteArray =
        ProtoWriter().message(2, ProtoWriter().varint(1, FEATURES.toLong())).toByteArray()

    fun remotePingResponse(value: Int): ByteArray =
        ProtoWriter().message(9, ProtoWriter().varint(1, value.toLong())).toByteArray()

    fun remoteKeyInject(keyCode: Int, direction: Int = DIRECTION_SHORT): ByteArray =
        ProtoWriter().message(
            10,
            ProtoWriter().varint(1, keyCode.toLong()).varint(2, direction.toLong())
        ).toByteArray()

    /** Lo que nos interesa de cada mensaje del TV en la sesión de control. */
    sealed interface RemoteEvent {
        data object Configure : RemoteEvent
        data object SetActive : RemoteEvent
        data class Ping(val value: Int) : RemoteEvent
        data class Started(val on: Boolean) : RemoteEvent
        data class Volume(val level: Int, val max: Int, val muted: Boolean) : RemoteEvent
        data object Error : RemoteEvent
        data object Other : RemoteEvent
    }

    fun parseRemote(data: ByteArray): RemoteEvent {
        val msg = decode(data)
        return when {
            msg.has(1) -> RemoteEvent.Configure
            msg.has(2) -> RemoteEvent.SetActive
            msg.has(3) -> RemoteEvent.Error
            msg.has(8) -> RemoteEvent.Ping(msg.message(8)?.int(1) ?: 0)
            msg.has(40) -> RemoteEvent.Started(msg.message(40)?.long(1) == 1L)
            msg.has(50) -> msg.message(50)!!.let { v ->
                RemoteEvent.Volume(
                    level = v.int(7) ?: 0,
                    max = v.int(6) ?: 0,
                    muted = v.long(8) == 1L
                )
            }
            else -> RemoteEvent.Other
        }
    }

    /** Huella SHA-256 (hex) de un certificado, para fijar el del TV después de emparejar. */
    fun fingerprint(encoded: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(encoded).joinToString("") { "%02x".format(it) }
}

/** Teclas del control remoto: códigos `KeyEvent` de Android. */
enum class AndroidTvKey(val code: Int, val label: String) {
    HOME(3, "Inicio"),
    BACK(4, "Atrás"),
    DPAD_UP(19, "Arriba"),
    DPAD_DOWN(20, "Abajo"),
    DPAD_LEFT(21, "Izquierda"),
    DPAD_RIGHT(22, "Derecha"),
    DPAD_CENTER(23, "Aceptar"),
    VOLUME_UP(24, "Subir volumen"),
    VOLUME_DOWN(25, "Bajar volumen"),
    POWER(26, "Encender o apagar"),
    MEDIA_PLAY_PAUSE(85, "Reproducir o pausar"),
    VOLUME_MUTE(164, "Silenciar")
}
