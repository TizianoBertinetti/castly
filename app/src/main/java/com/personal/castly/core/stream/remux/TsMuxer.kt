package com.personal.castly.core.stream.remux

import java.io.ByteArrayOutputStream

/**
 * Arma un MPEG-TS con las pistas dadas: PAT + PMT al principio de cada llamada (cada segmento, así
 * el TV puede engancharse en cualquiera) y un PES por cuadro, con el PCR en el video.
 *
 * Los contadores de continuidad son propios; si después pasa por TsContinuity, se renumeran igual.
 */
class TsMuxer(val tracks: List<EsTrack>) {

    private val pids = tracks.mapIndexed { i, track -> track to (FIRST_ES_PID + i) }.toMap()
    private val pcrPid = pids[tracks.firstOrNull { it.kind == EsKind.VIDEO } ?: tracks.first()]!!
    private val cc = HashMap<Int, Int>()

    /** [samples] en el orden en que tienen que salir (por DTS, mezclando pistas). */
    fun mux(samples: List<EsSample>): ByteArray {
        val out = ByteArrayOutputStream(samples.sumOf { it.data.size } * 21 / 20 + 2 * PACKET)
        writeSection(out, PAT_PID, pat())
        writeSection(out, PMT_PID, pmt())
        for (sample in samples) {
            val pid = pids[sample.track] ?: continue
            val isPcrCarrier = pid == pcrPid
            writePes(out, pid, pes(sample), pcr = if (isPcrCarrier) pcrFor(sample) else null, randomAccess = sample.keyframe)
        }
        return out.toByteArray()
    }

    private fun pcrFor(sample: EsSample): Long = (sample.dts - PCR_LEAD).coerceAtLeast(0L) and WRAP

    private fun pes(sample: EsSample): ByteArray {
        val withDts = sample.dts != sample.pts
        val headerData = if (withDts) 10 else 5
        val length = 3 + headerData + sample.data.size
        val pes = ByteArray(6 + length)
        pes[2] = 1
        pes[3] = sample.track.streamId.toByte()
        // Un cuadro de video puede pasar de 64 KB: largo 0 = "hasta el próximo PES"
        val declared = if (length > 0xFFFF) 0 else length
        pes[4] = (declared shr 8).toByte()
        pes[5] = declared.toByte()
        pes[6] = if (sample.track.kind == EsKind.VIDEO) 0x84.toByte() else 0x80.toByte() // data_alignment en video
        pes[7] = if (withDts) 0xC0.toByte() else 0x80.toByte()
        pes[8] = headerData.toByte()
        writeTimestamp(pes, 9, if (withDts) 0x3 else 0x2, sample.pts and WRAP)
        if (withDts) writeTimestamp(pes, 14, 0x1, sample.dts and WRAP)
        System.arraycopy(sample.data, 0, pes, 9 + headerData, sample.data.size)
        return pes
    }

    private fun writePes(out: ByteArrayOutputStream, pid: Int, pes: ByteArray, pcr: Long?, randomAccess: Boolean) {
        var pos = 0
        var first = true
        val packet = ByteArray(PACKET)
        while (pos < pes.size) {
            packet.fill(0xFF.toByte())
            packet[0] = SYNC
            packet[1] = ((if (first) 0x40 else 0) or (pid shr 8)).toByte()
            packet[2] = pid.toByte()
            // Campos del adaptation field en el primer paquete: PCR y "acá se puede empezar"
            val afFields = if (first && (pcr != null || randomAccess)) 1 + (if (pcr != null) 6 else 0) else 0
            val remaining = pes.size - pos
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
            System.arraycopy(pes, pos, packet, p, payload)
            out.write(packet)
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
        for (track in tracks) {
            val pid = pids[track]!!
            body.write(track.streamType)
            body.write(0xE0 or (pid shr 8)); body.write(pid and 0xFF)
            body.write(0xF0 or (track.descriptors.size shr 8)); body.write(track.descriptors.size and 0xFF)
            body.write(track.descriptors)
        }
        return section(0x02, 0x0001, body.toByteArray())
    }

    /** Sección PSI completa (con CRC) para [tableId], [idExtension] = transport_stream_id o program_number. */
    private fun section(tableId: Int, idExtension: Int, body: ByteArray): ByteArray {
        val length = 5 + body.size + 4
        val s = ByteArray(3 + length)
        s[0] = tableId.toByte()
        s[1] = (0xB0 or (length shr 8)).toByte()
        s[2] = length.toByte()
        s[3] = (idExtension shr 8).toByte()
        s[4] = idExtension.toByte()
        s[5] = 0xC1.toByte() // versión 0, vigente
        s[6] = 0
        s[7] = 0
        System.arraycopy(body, 0, s, 8, body.size)
        val crc = crc32(s, 0, s.size - 4)
        for (k in 0 until 4) s[s.size - 4 + k] = (crc ushr (24 - 8 * k)).toByte()
        return s
    }

    private fun writeSection(out: ByteArrayOutputStream, pid: Int, section: ByteArray) {
        val packet = ByteArray(PACKET) { 0xFF.toByte() }
        packet[0] = SYNC
        packet[1] = (0x40 or (pid shr 8)).toByte()
        packet[2] = pid.toByte()
        packet[3] = (0x10 or nextCc(pid)).toByte()
        packet[4] = 0 // pointer_field
        System.arraycopy(section, 0, packet, 5, section.size)
        out.write(packet)
    }

    companion object {
        private const val PACKET = 188
        private const val SYNC = 0x47.toByte()
        private const val PAT_PID = 0x0000
        private const val PMT_PID = 0x1000
        private const val FIRST_ES_PID = 0x100
        private const val WRAP = (1L shl 33) - 1
        /** El PCR va 0,7 s detrás del DTS, como ffmpeg: le da al TV ese margen de buffer. */
        private const val PCR_LEAD = 63_000L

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
