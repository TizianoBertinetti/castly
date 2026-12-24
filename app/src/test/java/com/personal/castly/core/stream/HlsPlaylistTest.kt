package com.personal.castly.core.stream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class HlsPlaylistTest {

    private val master = """
        #EXTM3U
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="es",URI="audio/es.m3u8"
        #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,CODECS="avc1.4d401e,mp4a.40.2"
        360/index.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=2800000,RESOLUTION=1280x720
        720/index.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=9000000,RESOLUTION=3840x2160
        2160/index.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,AUDIO="aud"
        1080/index.m3u8
    """.trimIndent()

    @Test
    fun `master se detecta y las variantes se resuelven contra la URL base`() {
        assertTrue(HlsPlaylist.isMaster(master))
        val variants = HlsPlaylist.parseMaster(master, "https://cdn.example.com/v/abc/master.m3u8?tok=1")
        assertEquals(4, variants.size)
        assertEquals("https://cdn.example.com/v/abc/360/index.m3u8", variants[0].url)
        assertEquals(800000L, variants[0].bandwidth)
        assertEquals(360, variants[0].height)
        assertEquals("aud", variants[3].audioGroup)
        assertTrue(variants[3].separateAudio)
        assertFalse(variants[0].separateAudio)
    }

    /** Un grupo de audio sin URI solo nombra el audio que ya viene adentro de la variante. */
    @Test
    fun `grupo de audio sin URI no es audio separado`() {
        val muxedGroup = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="estereo",NAME="Español",DEFAULT=YES
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,AUDIO="estereo"
            1080/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2800000,RESOLUTION=1280x720
            720/index.m3u8
        """.trimIndent()
        val variants = HlsPlaylist.parseMaster(muxedGroup, "https://cdn.example.com/master.m3u8")
        assertFalse(variants[0].separateAudio)
        assertEquals(1080, HlsPlaylist.pickVariant(variants)?.height)
    }

    @Test
    fun `pickVariant evita 4K y acepta el audio separado`() {
        val variants = HlsPlaylist.parseMaster(master, "https://cdn.example.com/master.m3u8")
        // 2160p excede al TV; el 1080p trae el audio aparte, que ahora se mezcla en el celular
        val picked = HlsPlaylist.pickVariant(variants)
        assertEquals(1080, picked?.height)
        assertEquals("https://cdn.example.com/audio/es.m3u8", picked?.audioUrl)
        assertNull(HlsPlaylist.pickVariant(emptyList()))
    }

    @Test
    fun `pickVariant prefiere H264 y nunca AV1`() {
        val variants = listOf(
            HlsVariant("av1", 9_000_000, 1080, "av01.0.08M.08,mp4a.40.2", null),
            HlsVariant("hevc", 6_000_000, 1080, "hvc1.1.6.L120.90,mp4a.40.2", null),
            HlsVariant("avc", 4_000_000, 720, "avc1.64001f,mp4a.40.2", null),
        )
        assertEquals("avc", HlsPlaylist.pickVariant(variants)?.url)
        assertEquals("hevc", HlsPlaylist.pickVariant(variants.take(2))?.url)
    }

    @Test
    fun `el audio aparte elige el latino`() {
        val text = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="English",LANGUAGE="en",DEFAULT=YES,URI="en.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="Castellano",LANGUAGE="es-ES",URI="es.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="Español Latino",LANGUAGE="es",URI="lat.m3u8"
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="s",NAME="Español",LANGUAGE="es",URI="subs/es.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=1280x720,AUDIO="a",SUBTITLES="s"
            v.m3u8
        """.trimIndent()
        val variant = HlsPlaylist.parseMaster(text, "https://x/m.m3u8").single()
        assertEquals("https://x/lat.m3u8", variant.audioUrl)
        assertEquals("s", variant.subtitleGroup)
        val subs = HlsPlaylist.parseRenditions(text, "https://x/m.m3u8").filter { it.type == "SUBTITLES" }
        assertEquals("https://x/subs/es.m3u8", subs.single().url)
    }

    @Test
    fun `master expone multi idioma de subtitulos en options ordenado por preferencia`() {
        val text = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="s",NAME="English",LANGUAGE="en",URI="subs/en.m3u8"
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="s",LANGUAGE="fr",URI="subs/fr.m3u8"
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="s",NAME="Español Latino",LANGUAGE="es-419",URI="subs/lat.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720,SUBTITLES="s"
            720.m3u8
        """.trimIndent()
        val opts = HlsPlaylist.options(text, "https://cdn.example.com/master.m3u8")
        assertTrue(opts.hasSpanishSubtitles)
        assertEquals(listOf("https://cdn.example.com/subs/lat.m3u8", "https://cdn.example.com/subs/en.m3u8", "https://cdn.example.com/subs/fr.m3u8"), opts.subtitles.map { it.url })
        assertEquals("Español Latino", opts.subtitles.first().label)
    }

    @Test
    fun `EXT-X-MAP con BYTERANGE`() {
        val p = HlsPlaylist.parseMedia(
            """
            #EXTM3U
            #EXT-X-MAP:URI="all.mp4",BYTERANGE="720@0"
            #EXTINF:4,
            #EXT-X-BYTERANGE:1000@720
            all.mp4
            #EXT-X-ENDLIST
            """.trimIndent(),
            "https://x/v.m3u8"
        )
        assertEquals(0L until 720L, p.initByteRange)
        assertEquals(720L until 1720L, p.segments.single().byteRange)
    }

    @Test
    fun `media playlist VOD con claves AES y byte ranges`() {
        val text = """
            #EXTM3U
            #EXT-X-TARGETDURATION:10
            #EXT-X-MEDIA-SEQUENCE:5
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin",IV=0x000102030405060708090a0b0c0d0e0f
            #EXTINF:9.009,
            seg5.ts
            #EXT-X-DISCONTINUITY
            #EXT-X-KEY:METHOD=NONE
            #EXT-X-BYTERANGE:1000@200
            #EXTINF:4.5,
            https://other.example.com/seg6.ts
            #EXT-X-BYTERANGE:500
            #EXTINF:3,
            seg7.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val p = HlsPlaylist.parseMedia(text, "https://cdn.example.com/hls/720/index.m3u8")
        assertEquals(3, p.segments.size)
        assertFalse(p.isLive)
        assertFalse(p.isFragmentedMp4)
        assertEquals(16.509, p.totalDurationSec, 0.001)

        val s5 = p.segments[0]
        assertEquals(5L, s5.sequence)
        assertEquals("https://cdn.example.com/hls/720/seg5.ts", s5.url)
        assertEquals("AES-128", s5.key?.method)
        assertEquals("https://cdn.example.com/hls/720/key.bin", s5.key?.uri)
        assertEquals(15, s5.key?.iv?.get(15)?.toInt())

        val s6 = p.segments[1]
        assertNull(s6.key)
        assertTrue(s6.discontinuity)
        assertEquals(200L..1199L, s6.byteRange)
        assertEquals(1200L..1699L, p.segments[2].byteRange) // offset implicito = fin del anterior
    }

    @Test
    fun `live y fMP4 se detectan`() {
        val text = """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:6.0,
            s1.m4s
        """.trimIndent()
        val p = HlsPlaylist.parseMedia(text, "https://cdn.example.com/a/b.m3u8")
        assertTrue(p.isLive)
        assertTrue(p.isFragmentedMp4)
        assertEquals("https://cdn.example.com/a/init.mp4", p.initSegmentUrl)
    }

    @Test
    fun `IV por defecto es el numero de secuencia big endian`() {
        val iv = HlsPlaylist.sequenceIv(0x0102L)
        assertEquals(16, iv.size)
        assertEquals(0x01, iv[14].toInt())
        assertEquals(0x02, iv[15].toInt())
        assertEquals(0, iv[0].toInt())
    }

    @Test
    fun `decryptAes128 revierte el cifrado de un segmento`() {
        val key = ByteArray(16) { it.toByte() }
        val iv = HlsPlaylist.sequenceIv(42)
        val plain = ByteArray(188 * 3) { 0x47 }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        }
        val encrypted = cipher.doFinal(plain)
        assertArrayEquals(plain, HlsStreamer.decryptAes128(encrypted, key, iv))
    }

    @Test
    fun `stripToTsSync quita cabeceras PNG falsas delante del TS`() {
        val ts = ByteArray(188 * 4).also { for (i in it.indices step 188) it[i] = 0x47 }
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(60)
        val stripped = HlsStreamer.stripToTsSync(fakePng + ts)
        assertArrayEquals(ts, stripped)
        // Un TS limpio se devuelve tal cual (misma instancia, sin copiar)
        assertTrue(HlsStreamer.stripToTsSync(ts) === ts)
    }

    @Test
    fun `atributos con comas dentro de comillas`() {
        val attrs = HlsPlaylist.parseAttributes("""BANDWIDTH=1,CODECS="avc1.4d401e,mp4a.40.2",RESOLUTION=1x2""")
        assertEquals("avc1.4d401e,mp4a.40.2", attrs["CODECS"])
        assertEquals("1x2", attrs["RESOLUTION"])
    }

    @Test
    fun `conserva EXT-X-MAP por segmento entre discontinuidades`() {
        val playlist = HlsPlaylist.parseMedia(
            """
            #EXTM3U
            #EXT-X-MAP:URI="init1.mp4",BYTERANGE="500@0"
            #EXTINF:4.0,
            seg1.m4s
            #EXT-X-DISCONTINUITY
            #EXT-X-MAP:URI="init2.mp4"
            #EXTINF:4.0,
            seg2.m4s
            #EXT-X-ENDLIST
            """.trimIndent(),
            "https://cdn.example.com/v/list.m3u8"
        )
        assertEquals("https://cdn.example.com/v/init1.mp4", playlist.initSegmentUrl)
        assertEquals(0L until 500L, playlist.initByteRange)
        assertEquals(HlsInitMap("https://cdn.example.com/v/init1.mp4", 0L until 500L), playlist.segments[0].initMap)
        assertEquals(HlsInitMap("https://cdn.example.com/v/init2.mp4", null), playlist.segments[1].initMap)
        assertTrue(playlist.segments[1].discontinuity)
    }

    @Test
    fun `master conserva audio muxed sin URI frente a audio externo en options y parseMaster`() {
        val mixedMaster = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Español",LANGUAGE="es",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",LANGUAGE="en",URI="audio/en.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,AUDIO="aud"
            720/index.m3u8
        """.trimIndent()
        val opts = HlsPlaylist.options(mixedMaster, "https://cdn.example.com/master.m3u8")
        assertEquals(listOf("es", "en"), opts.audios.map { it.key })

        // Por defecto gana el audio muxed en español: no usa audio separado externo
        val defaultVariant = HlsPlaylist.parseMaster(mixedMaster, "https://cdn.example.com/master.m3u8").single()
        assertFalse(defaultVariant.separateAudio)
        assertNull(defaultVariant.audioUrl)
        assertTrue(defaultVariant.audioSpanish)

        // Si elige el externo ("en"), sí usa su URI
        val engVariant = HlsPlaylist.parseMaster(mixedMaster, "https://cdn.example.com/master.m3u8", audioKey = "en").single()
        assertTrue(engVariant.separateAudio)
        assertEquals("https://cdn.example.com/audio/en.m3u8", engVariant.audioUrl)
        assertFalse(engVariant.audioSpanish)
    }

    @Test
    fun `tolera IV malformado o largo e ignora byteranges con largo cero`() {
        val playlist = HlsPlaylist.parseMedia(
            """
            #EXTM3U
            #EXT-X-MAP:URI="init.mp4",BYTERANGE="0@0"
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin",IV=0xZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZ1234
            #EXT-X-BYTERANGE:0@100
            #EXTINF:4.0,
            seg0.aac
            #EXT-X-ENDLIST
            """.trimIndent(),
            "https://cdn.example.com/v/list.m3u8"
        )
        assertNull(playlist.initByteRange)
        assertNull(playlist.segments.single().key?.iv)
        assertNull(playlist.segments.single().byteRange)

        // PackedAudio reconocible no debe pasarse por stripToTsSync aunque tenga byte 0x47 adentro (B4-39)
        val aacAdts = ByteArray(20).apply { this[0] = 0xFF.toByte(); this[1] = 0xF1.toByte(); this[5] = 0x47 }
        assertTrue(com.personal.castly.core.stream.remux.PackedAudio.looksLikePackedAudio(aacAdts))
        assertFalse(com.personal.castly.core.stream.remux.PackedAudio.looksLikePackedAudio(ByteArray(400).apply { this[0] = 0x47 }))
    }

    @Test
    fun `liveDvrDurationSec y liveSequenceBehind permiten retroceder y volver al vivo en HLS con ventana DVR`() {
        // 15 segmentos de 5s = 75s en vivo (sin ENDLIST), secuencia 100..114
        val segments = (0 until 15).map { idx ->
            HlsSegment(
                url = "https://cdn.example/seg$idx.ts",
                durationSec = 5.0,
                sequence = 100L + idx,
                key = null,
                byteRange = null,
                discontinuity = false
            )
        }
        val liveWithDvr = HlsMediaPlaylist(
            targetDurationSec = 5.0,
            mediaSequence = 100L,
            segments = segments,
            endList = false,
            initSegmentUrl = null
        )
        // Borde en vivo es el último menos LIVE_START_OFFSET (3 -> índice 11, seq 111)
        val dvrSec = HlsStreamer.liveDvrDurationSec(liveWithDvr)
        assertTrue("Debe detectar ventana DVR >= 20s (dio $dvrSec)", dvrSec >= 20.0)

        val (liveEdgeSeq, liveBehind) = HlsStreamer.liveSequenceBehind(liveWithDvr, 0.0)
        assertEquals(0.0, liveBehind, 0.01)

        // Retroceder 15s (3 segmentos de 5s hacia atrás desde el borde en vivo)
        val (rewoundSeq, rewoundBehind) = HlsStreamer.liveSequenceBehind(liveWithDvr, 15.0)
        assertEquals(liveEdgeSeq - 3L, rewoundSeq)
        assertEquals(15.0, rewoundBehind, 0.01)

        // Retroceder más allá de la ventana DVR queda topeado al segmento más viejo (seq 100)
        val (clampedSeq, _) = HlsStreamer.liveSequenceBehind(liveWithDvr, 999.0)
        assertEquals(100L, clampedSeq)

        // Un vivo corto sin ventana DVR (< 20s) no habilita controles DVR
        val tinyLive = liveWithDvr.copy(segments = segments.take(4))
        assertEquals(0.0, HlsStreamer.liveDvrDurationSec(tinyLive), 0.01)

        // Un VOD (endList = true) devuelve 0 en liveDvrDurationSec
        assertEquals(0.0, HlsStreamer.liveDvrDurationSec(liveWithDvr.copy(endList = true)), 0.01)
    }

    @Test
    fun `baja latencia arranca en el ultimo segmento para chunks de 6s y en el penultimo para chunks de 2s`() {
        val segs6s = (0 until 10).map { i ->
            HlsSegment("https://cdn/s$i.m4s", 6.0, 528L + i, key = null, byteRange = null, discontinuity = false)
        }
        val live6s = HlsMediaPlaylist(6.0, 528L, segs6s, endList = false, initSegmentUrl = null)
        // Normal: 3 segmentos atrás (índice 6 -> seq 534, 24s detrás del final)
        assertEquals(6, HlsStreamer.liveEdgeIndex(live6s, lowLatency = false))
        assertEquals(534L, HlsStreamer.liveSequenceBehind(live6s, 0.0, lowLatency = false).first)
        // Baja latencia (>= 3s): último segmento (índice 9 -> seq 537, 18s más cerca del vivo)
        assertEquals(9, HlsStreamer.liveEdgeIndex(live6s, lowLatency = true))
        assertEquals(537L, HlsStreamer.liveSequenceBehind(live6s, 0.0, lowLatency = true).first)

        val segs2s = (0 until 10).map { i ->
            HlsSegment("https://cdn/c$i.ts", 2.0, 200L + i, key = null, byteRange = null, discontinuity = false)
        }
        val live2s = HlsMediaPlaylist(2.0, 200L, segs2s, endList = false, initSegmentUrl = null)
        // Baja latencia (< 3s): penúltimo segmento (índice 8 -> seq 208, 1 segmento de colchón)
        assertEquals(8, HlsStreamer.liveEdgeIndex(live2s, lowLatency = true))
        assertEquals(208L, HlsStreamer.liveSequenceBehind(live2s, 0.0, lowLatency = true).first)
    }

    /** El audio original es "en" en los archivos separados y "en-US" en el HLS. */
    @Test
    fun audioKeyWithoutRegionMatchesRegionalRendition() {
        val text = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",LANGUAGE="es",NAME="Español - dubbed",DEFAULT=NO,URI="es.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",LANGUAGE="en-US",NAME="English - original",DEFAULT=NO,URI="en.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=1000000,RESOLUTION=1280x720,CODECS="avc1.64001f,mp4a.40.2",AUDIO="a"
            v.m3u8
        """.trimIndent()
        assertEquals("https://x/en.m3u8", HlsPlaylist.parseMaster(text, "https://x/m.m3u8", "en").single().audioUrl)
        assertEquals("https://x/es.m3u8", HlsPlaylist.parseMaster(text, "https://x/m.m3u8").single().audioUrl)
    }
}
