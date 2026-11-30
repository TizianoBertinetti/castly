package com.personal.castly.core.stream.remux

import java.io.ByteArrayOutputStream
import java.io.OutputStream

/**
 * Arma un MPEG-TS con las pistas dadas: PAT + PMT al principio de cada llamada (cada segmento, así
 * el TV puede engancharse en cualquiera) y un PES por cuadro, con el PCR en el video.
 *
 * También expone [writePatPmt] y [writeSample] para streams en vivo de baja latencia reutilizando los
 * mismos buffers internos sin asignar un array PES por cuadro.
 *
 * Los contadores de continuidad son propios; si después pasa por TsContinuity, se renumeran igual.
 */
class TsMuxer(val tracks: List<EsTrack>, private val pmtVersion: Int = 0) {

    private val pids = tracks.mapIndexed { i, track -> track to (FIRST_ES_PID + i) }.toMap()
    private val pcrPid = pids[tracks.firstOrNull { it.kind == EsKind.VIDEO } ?: tracks.first()]!!
    private val cc = HashMap<Int, Int>()
    private val packet = ByteArray(PACKET)
    private val pesHeader = ByteArray(MAX_PES_HEADER)
    private val patSection: ByteArray by lazy { pat() }
    private val pmtSection: ByteArray by lazy { pmt() }

    /** [samples] en el orden en que tienen que salir (por DTS, mezclando pistas). */
    fun mux(samples: List<EsSample>): ByteArray {
        val out = ByteArrayOutputStream(samples.sumOf { it.data.size } * 21 / 20 + 2 * PACKET)
        writePatPmt(out)
        for (sample in samples) {
            writeSample(out, sample)
        }
        return out.toByteArray()
    }

    /** Escribe las tablas PAT y PMT actuales sobre [out] (ideal al inicio de cada keyframe en vivo). */
    fun writePatPmt(out: OutputStream) {
        writeSection(out, PAT_PID, patSection)
        writeSection(out, PMT_PID, pmtSection)
    }

    /** Serializa un cuadro o muestra de audio en paquetes de 188 bytes sobre [out] sin copias intermedias. */
    fun writeSample(out: OutputStream, sample: EsSample) {
        writeSample(out, sample.track, sample.pts, sample.dts, sample.keyframe, sample.data, sample.data.size)
    }

    /** Variante con [length] explícito para reutilizar un búfer compartido sin realocar arreglos por cuadro. */
    fun writeSample(
        out: OutputStream,
        track: EsTrack,
        pts: Long,
        dts: Long,
        keyframe: Boolean,
        data: ByteArray,
        length: Int = data.size
    ) {
        val pid = pids[track] ?: return
        val boundedLen = length.coerceIn(0, data.size)
        val isPcrCarrier = pid == pcrPid
        val headerLen = buildPesHeader(track, pts, dts, boundedLen)
        writePes(
            out = out,
            pid = pid,
            headerLen = headerLen,
            data = data,
            dataLength = boundedLen,
            pcr = if (isPcrCarrier) pcrFor(dts) else null,
            randomAccess = keyframe
        )
    }

    private fun pcrFor(dts: Long): Long = (dts - PCR_LEAD) and WRAP

    private fun buildPesHeader(track: EsTrack, pts: Long, dts: Long, dataLength: Int): Int {
        val safePts = if (wrapped33((pts - dts) and WRAP) < 0L) dts else pts
        val pts33 = safePts and WRAP
        val dts33 = dts and WRAP
        val withDts = dts33 != pts33
        val headerData = if (withDts) 10 else 5
        val length = 3 + headerData + dataLength
        pesHeader[0] = 0
        pesHeader[1] = 0
        pesHeader[2] = 1
        pesHeader[3] = track.streamId.toByte()
        // Un cuadro de video puede pasar de 64 KB: largo 0 = "hasta el próximo PES"
        val declared = if (length > 0xFFFF) 0 else length
        pesHeader[4] = (declared shr 8).toByte()
        pesHeader[5] = declared.toByte()
        pesHeader[6] = if (track.kind == EsKind.VIDEO) 0x84.toByte() else 0x80.toByte() // data_alignment en video
        pesHeader[7] = if (withDts) 0xC0.toByte() else 0x80.toByte()
        pesHeader[8] = headerData.toByte()
        writeTimestamp(pesHeader, 9, if (withDts) 0x3 else 0x2, pts33)
        if (withDts) writeTimestamp(pesHeader, 14, 0x1, dts33)
        return 9 + headerData
    }

    private fun writePes(
        out: OutputStream,
        pid: Int,
        headerLen: Int,
        data: ByteArray,
        dataLength: Int,
        pcr: Long?,
        randomAccess: Boolean
    ) {
        val totalSize = headerLen + dataLength
        var pos = 0
        var first = true
        while (pos < totalSize) {
            packet.fill(0xFF.toByte())
            packet[0] = SYNC
            packet[1] = ((if (first) 0x40 else 0) or (pid shr 8)).toByte()
            packet[2] = pid.toByte()
            // Campos del adaptation field en el primer paquete: PCR y "acá se puede empezar"
            val afFields = if (first && (pcr != null || randomAccess)) 1 + (if (pcr != null) 6 else 0) else 0
            val remaining = totalSize - pos
            val room = PACKET - 4 - (if (afFields > 0) 1 + afFields else 0)
            val payload = minOf(room, remaining)
            // Lo que sobra del paquete se rellena dentro del adaptation field
            val stuffing = room - payload
            val afLength = when {
                afFields > 0 -> afFields + stuffing
                stuffing > 0 -> stuffing - 1 // el byte de largo también cuenta como relleno
                else -> -1
            }
            packet[3] = ((if (afLength >= 0) 0x30 else 0x10) or nextCc(pid)).toByte()
            var p = 4
            if (afLength >= 0) {
                packet[p++] = afLength.toByte()
                if (afLength > 0) {
                    var flags = 0
                    if (first && randomAccess) flags = flags or 0x40
                    if (first && pcr != null) flags = flags or 0x10
                    packet[p++] = flags.toByte()
                    if (first && pcr != null) {
                        packet[p++] = (pcr shr 25).toByte()
                        packet[p++] = (pcr shr 17).toByte()
                        packet[p++] = (pcr shr 9).toByte()
                        packet[p++] = (pcr shr 1).toByte()
                        packet[p++] = (((pcr and 1L).toInt() shl 7) or 0x7E).toByte()
                        packet[p++] = 0
                    }
                    p = 4 + 1 + afLength // el resto del adaptation field ya es 0xFF
                }
            }
            if (pos < headerLen) {
                val fromHeader = minOf(payload, headerLen - pos)
                System.arraycopy(pesHeader, pos, packet, p, fromHeader)
                val fromData = payload - fromHeader
                if (fromData > 0) {
                    System.arraycopy(data, 0, packet, p + fromHeader, fromData)
                }
            } else {
                System.arraycopy(data, pos - headerLen, packet, p, payload)
            }
            out.write(packet, 0, PACKET)
            pos += payload
            first = false
        }
    }

    private fun nextCc(pid: Int): Int {
        val n = cc[pid] ?: 0
        cc[pid] = (n + 1) and 0x0F
        return n
    }

    private fun pat(): ByteArray = section(0x00, 0x0001, byteArrayOf(0x00, 0x01, (0xE0 or (PMT_PID shr 8)).toByte(), PMT_PID.toByte()))

    private fun pmt(): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(0xE0 or (pcrPid shr 8)); body.write(pcrPid and 0xFF)
        body.write(0xF0); body.write(0x00) // sin program_info
        // section_length max PSI = 1021; restar 5 (sintaxis) + 4 (program) + 4 (CRC) + 5/pista
        var remainingDesc = (MAX_PSI_SECTION_LENGTH - 5 - 4 - 4 - tracks.size * 5).coerceAtLeast(0)
        for (track in tracks) {
            val pid = pids[track]!!
            val descriptors = if (track.descriptors.size <= remainingDesc) track.descriptors else ByteArray(0)
            remainingDesc -= descriptors.size
            body.write(track.streamType)
            body.write(0xE0 or (pid shr 8)); body.write(pid and 0xFF)
            body.write(0xF0 or (descriptors.size shr 8)); body.write(descriptors.size and 0xFF)
            body.write(descriptors)
        }
        return section(0x02, 0x0001, body.toByteArray(), version = pmtVersion and 0x1F)
    }

    /** Sección PSI completa (con CRC) para [tableId], [idExtension] = transport_stream_id o program_number. */
    private fun section(tableId: Int, idExtension: Int, body: ByteArray, version: Int = 0): ByteArray {
        val length = 5 + body.size + 4
        val s = ByteArray(3 + length)
        s[0] = tableId.toByte()
        s[1] = (0xB0 or (length shr 8)).toByte()
        s[2] = length.toByte()
        s[3] = (idExtension shr 8).toByte()
        s[4] = idExtension.toByte()
        s[5] = (0xC1 or ((version and 0x1F) shl 1)).toByte() // vigente, con version_number (5 bits)
        s[6] = 0
        s[7] = 0
        System.arraycopy(body, 0, s, 8, body.size)
        val crc = crc32(s, 0, s.size - 4)
        for (k in 0 until 4) s[s.size - 4 + k] = (crc ushr (24 - 8 * k)).toByte()
        return s
    }

    private fun writeSection(out: OutputStream, pid: Int, section: ByteArray) {
        var pos = 0
        var first = true
        while (pos < section.size) {
            packet.fill(0xFF.toByte())
            packet[0] = SYNC
            packet[1] = ((if (first) 0x40 else 0) or (pid shr 8)).toByte()
            packet[2] = pid.toByte()
            packet[3] = (0x10 or nextCc(pid)).toByte()
            var offset = 4
            if (first) {
                packet[offset++] = 0 // pointer_field
                first = false
            }
            val slice = minOf(section.size - pos, PACKET - offset)
            System.arraycopy(section, pos, packet, offset, slice)
            out.write(packet, 0, PACKET)
            pos += slice
        }
    }

    companion object {
        private const val PACKET = 188
        private const val MAX_PES_HEADER = 19
        private const val SYNC = 0x47.toByte()
        private const val PAT_PID = 0x0000
        private const val PMT_PID = 0x1000
        private const val FIRST_ES_PID = 0x100
        private const val MAX_PSI_SECTION_LENGTH = 1021
        private const val WRAP = (1L shl 33) - 1
        private const val HALF_RANGE = 1L shl 32
        /** El PCR va 0,7 s detrás del DTS, como ffmpeg: le da al TV ese margen de buffer. */
        private const val PCR_LEAD = 63_000L

        private fun wrapped33(delta: Long): Long = when {
            delta > HALF_RANGE -> delta - (WRAP + 1)
            delta < -HALF_RANGE -> delta + (WRAP + 1)
            else -> delta
        }

        private fun writeTimestamp(d: ByteArray, o: Int, prefix: Int, ts: Long) {
            d[o] = ((prefix shl 4) or (((ts shr 30) and 0x07).toInt() shl 1) or 1).toByte()
            d[o + 1] = (ts shr 22).toByte()
            d[o + 2] = ((((ts shr 15) and 0x7F).toInt() shl 1) or 1).toByte()
            d[o + 3] = (ts shr 7).toByte()
            d[o + 4] = (((ts and 0x7F).toInt() shl 1) or 1).toByte()
        }

        /** CRC-32 de MPEG-2 (polinomio 0x04C11DB7, sin reflejar). */
        internal fun crc32(d: ByteArray, from: Int, to: Int): Int {
            var crc = -1
            for (i in from until to) {
                crc = crc xor ((d[i].toInt() and 0xFF) shl 24)
                repeat(8) { crc = if (crc and Int.MIN_VALUE != 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
            }
            return crc
        }
    }
}
