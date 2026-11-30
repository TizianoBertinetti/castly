package com.personal.castly.core.stream.lab

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Genera con ffmpeg los HLS de prueba (una sola vez; quedan en app/build/hls-lab/fixtures).
 * Video de prueba 320x180 a 25 fps con un tono de 440 Hz, keyframe cada 2 s = segmentos de 2 s.
 */
object HlsFixtures {

    val labDir = File("build/hls-lab").absoluteFile
    val dir = File(labDir, "fixtures")

    val ffmpeg: File? by lazy { findTool("ffmpeg") }
    val ffprobe: File? by lazy { findTool("ffprobe") }

    private const val VERSION = "5" // subir si cambian los fixtures para regenerarlos

    fun ensure() {
        val stamp = File(dir, "version")
        if (stamp.exists() && stamp.readText() == VERSION) return
        dir.deleteRecursively()
        dir.mkdirs()

        // VOD TS básico (12 s, 6 segmentos)
        hls("ts", seconds = 12)
        // Vivo: 30 s para que la ventana pueda avanzar
        hls("live", seconds = 30)
        // Master con dos calidades con audio y una 4K que nunca debería elegirse
        hls("master/360", seconds = 12, size = "640x360")
        hls("master/180", seconds = 12)
        File(dir, "master/index.m3u8").writeText(
            """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=400000,RESOLUTION=320x180,CODECS="avc1.42c01e,mp4a.40.2"
            180/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=640x360,CODECS="avc1.42c01e,mp4a.40.2"
            360/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=20000000,RESOLUTION=3840x2160,CODECS="avc1.640033,mp4a.40.2"
            2160/no-existe.m3u8
            """.trimIndent()
        )
        // AES-128 sin IV en el playlist (IV = número de secuencia)
        File(dir, "aes").mkdirs()
        File(dir, "aes/key.bin").writeBytes(ByteArray(16) { (it * 7 + 3).toByte() })
        File(dir, "aes/keyinfo").writeText("key.bin\n${File(dir, "aes/key.bin").path}\n")
        hls("aes", seconds = 12, extra = listOf("-hls_key_info_file", File(dir, "aes/keyinfo").path))
        // fMP4 / CMAF
        hls("fmp4", seconds = 12, extra = listOf("-hls_segment_type", "fmp4", "-hls_fmp4_init_filename", "init.mp4"))
        // Un solo archivo con EXT-X-BYTERANGE
        hls("byterange", seconds = 12, extra = listOf("-hls_flags", "single_file"))
        // Audio en pista separada (video sin audio + audio sin video)
        hls("separate/video", seconds = 12, audio = false)
        hls("separate/audio", seconds = 12, video = false)
        File(dir, "separate/index.m3u8").writeText(
            """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Español",DEFAULT=YES,AUTOSELECT=YES,URI="audio/index.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=500000,RESOLUTION=320x180,CODECS="avc1.42c01e,mp4a.40.2",AUDIO="aud"
            video/index.m3u8
            """.trimIndent()
        )
        // Audio aparte en AAC "empaquetado" (.aac con ID3 que dice el tiempo), como el bipbop de Apple
        packedAudio()
        // fMP4 con video y audio en playlists separados (CMAF, como Vimeo)
        hls("cmaf/video", seconds = 12, audio = false, extra = listOf("-hls_segment_type", "fmp4", "-hls_fmp4_init_filename", "init.mp4"))
        hls("cmaf/audio", seconds = 12, video = false, extra = listOf("-hls_segment_type", "fmp4", "-hls_fmp4_init_filename", "init.mp4"))
        File(dir, "cmaf/index.m3u8").writeText(
            """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="English",LANGUAGE="en",DEFAULT=YES,URI="audio/index.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=500000,RESOLUTION=320x180,CODECS="avc1.42c01e,mp4a.40.2",AUDIO="a"
            video/index.m3u8
            """.trimIndent()
        )
        // Como YouTube en alta calidad: video y audio en dos MP4 fragmentados con su índice (sidx)
        dash()
        // Publicidad insertada: otro encode (otros tiempos) entre EXT-X-DISCONTINUITY
        hls("ad", seconds = 4, source = "smptebars=s=320x180:r=25", tone = 880)
        val main = segmentsOf("ts")
        val ad = segmentsOf("ad")
        File(dir, "discontinuity.m3u8").writeText(buildString {
            appendLine("#EXTM3U"); appendLine("#EXT-X-VERSION:3"); appendLine("#EXT-X-TARGETDURATION:2")
            appendLine("#EXT-X-MEDIA-SEQUENCE:0"); appendLine("#EXT-X-PLAYLIST-TYPE:VOD")
            main.take(2).forEach { appendLine("#EXTINF:2.0,"); appendLine("ts/$it") }
            appendLine("#EXT-X-DISCONTINUITY")
            ad.forEach { appendLine("#EXTINF:2.0,"); appendLine("ad/$it") }
            appendLine("#EXT-X-DISCONTINUITY")
            main.drop(2).forEach { appendLine("#EXTINF:2.0,"); appendLine("ts/$it") }
            appendLine("#EXT-X-ENDLIST")
        })
        // SAMPLE-AES: no lo podemos desencriptar
        File(dir, "sampleaes.m3u8").writeText(
            File(dir, "ts/index.m3u8").readText()
                .replace("#EXTINF", "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://clave\"\n#EXTINF", ignoreCase = false)
                .replace(Regex("seg"), "ts/seg")
        )
        stamp.writeText(VERSION)
    }

    /**
     * Un VOD largo para [FixtureServer.override]: "largo.m3u8" con [total] segmentos de 2 s (repiten
     * los de ts/, ~177 KB cada uno). Desde el segmento [expiresAt] dan 403, como un enlace que vence.
     */
    fun longVod(server: FixtureServer, total: Int, expiresAt: Int = Int.MAX_VALUE): (String) -> FixtureServer.Response? {
        val segments = segmentsOf("ts")
        val playlist = buildString {
            appendLine("#EXTM3U"); appendLine("#EXT-X-VERSION:3"); appendLine("#EXT-X-TARGETDURATION:2")
            appendLine("#EXT-X-MEDIA-SEQUENCE:0"); appendLine("#EXT-X-PLAYLIST-TYPE:VOD")
            repeat(total) { appendLine("#EXTINF:2.0,"); appendLine("largo/$it.ts") }
            appendLine("#EXT-X-ENDLIST")
        }.toByteArray()
        return { path ->
            when {
                path == "largo.m3u8" -> FixtureServer.Response(200, playlist, "application/vnd.apple.mpegurl")
                path.startsWith("largo/") -> {
                    val n = path.removePrefix("largo/").removeSuffix(".ts").toInt()
                    if (n >= expiresAt) FixtureServer.Response(403, "vencido".toByteArray(), "text/plain")
                    else FixtureServer.Response(200, server.file("ts/" + segments[n % segments.size]), "video/mp2t")
                }
                else -> null
            }
        }
    }

    /**
     * "packed/": video TS sin audio + audio en .aac (ADTS) de 2 s con un tag ID3 que dice en qué
     * tiempo del TS arranca cada pedazo (RFC 8216 §3.4).
     */
    private fun packedAudio() {
        hls("packed/video", seconds = 12, audio = false)
        val out = File(dir, "packed/audio").apply { mkdirs() }
        val adts = File(out, "all.aac")
        run(listOf(ffmpeg!!.path, "-y", "-v", "error", "-f", "lavfi", "-i", "sine=f=440:sample_rate=44100", "-t", "12",
            "-c:a", "aac", "-b:a", "64k", "-f", "adts", adts.path))
        val videoStart = TsAnalyzer.analyze(File(dir, "packed/video/" + segmentsOf("packed/video").first()).readBytes()).startSec("video")!!
        val frames = adtsFrames(adts.readBytes())
        val perSegment = (2.0 * 44100 / 1024).toInt() + 1
        val playlist = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:3\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:VOD\n")
        frames.chunked(perSegment).forEachIndexed { i, chunk ->
            val startTicks = ((videoStart + i * perSegment * 1024.0 / 44100) * 90_000).toLong()
            File(out, "seg$i.aac").writeBytes(id3Timestamp(startTicks) + chunk.reduce { a, b -> a + b })
            playlist.append("#EXTINF:%.5f,\nseg$i.aac\n".format(java.util.Locale.ROOT, chunk.size * 1024.0 / 44100))
        }
        playlist.append("#EXT-X-ENDLIST\n")
        File(out, "index.m3u8").writeText(playlist.toString())
        adts.delete()
        File(dir, "packed/index.m3u8").writeText(
            """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aac",NAME="Español",LANGUAGE="es",DEFAULT=YES,URI="audio/index.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=500000,RESOLUTION=320x180,CODECS="avc1.42c01e,mp4a.40.2",AUDIO="aac"
            video/index.m3u8
            """.trimIndent()
        )
    }

    private fun adtsFrames(d: ByteArray): List<ByteArray> {
        val frames = ArrayList<ByteArray>()
        var p = 0
        while (p + 7 <= d.size) {
            val length = ((d[p + 3].toInt() and 0x03) shl 11) or ((d[p + 4].toInt() and 0xFF) shl 3) or ((d[p + 5].toInt() and 0xE0) shr 5)
            if (length < 7) break
            frames += d.copyOfRange(p, minOf(p + length, d.size))
            p += length
        }
        return frames
    }

    /** Tag ID3v2.4 con el PRIV com.apple.streaming.transportStreamTimestamp. */
    private fun id3Timestamp(ticks: Long): ByteArray {
        val owner = "com.apple.streaming.transportStreamTimestamp".toByteArray(Charsets.ISO_8859_1) + 0
        val body = owner + ByteArray(8) { (ticks ushr (56 - 8 * it)).toByte() }
        fun syncsafe(n: Int) = byteArrayOf((n shr 21 and 0x7F).toByte(), (n shr 14 and 0x7F).toByte(), (n shr 7 and 0x7F).toByte(), (n and 0x7F).toByte())
        val frame = "PRIV".toByteArray() + syncsafe(body.size) + byteArrayOf(0, 0) + body
        return "ID3".toByteArray() + byteArrayOf(4, 0, 0) + syncsafe(frame.size) + frame
    }

    /** Rangos de init (ftyp + moov) e índice (sidx) de cada MP4 de [dash], como los da YouTube. */
    data class DashPart(val file: String, val init: LongRange, val index: LongRange)

    val dashParts: List<DashPart> by lazy {
        listOf("dash/video.mp4", "dash/audio.mp4").map { name ->
            val d = File(dir, name).readBytes()
            var p = 0L
            var initEnd = -1L
            var index: LongRange? = null
            while (p + 8 <= d.size) {
                val i = p.toInt()
                val size = ((d[i].toLong() and 0xFF) shl 24) or ((d[i + 1].toLong() and 0xFF) shl 16) or ((d[i + 2].toLong() and 0xFF) shl 8) or (d[i + 3].toLong() and 0xFF)
                when (String(d, i + 4, 4, Charsets.ISO_8859_1)) {
                    "moov" -> initEnd = p + size - 1
                    "sidx" -> if (index == null) index = p until p + size
                }
                if (size < 8) break
                p += size
            }
            DashPart(name, 0L..initEnd, index ?: error("$name sin sidx"))
        }
    }

    private fun dash() {
        val out = File(dir, "dash").apply { mkdirs() }
        val common = listOf("-movflags", "+dash+global_sidx+frag_keyframe", "-frag_duration", "2000000")
        run(listOf(ffmpeg!!.path, "-y", "-v", "error", "-f", "lavfi", "-i", "testsrc2=s=320x180:r=25", "-t", "12",
            "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-g", "50", "-keyint_min", "50", "-sc_threshold", "0") +
            common + File(out, "video.mp4").path)
        run(listOf(ffmpeg!!.path, "-y", "-v", "error", "-f", "lavfi", "-i", "sine=f=440:sample_rate=44100", "-t", "12",
            "-c:a", "aac", "-b:a", "64k") + common + File(out, "audio.mp4").path)
    }

    /** Nombres de los segmentos de un playlist generado. */
    fun segmentsOf(name: String): List<String> =
        File(dir, "$name/index.m3u8").readLines().filter { it.isNotBlank() && !it.startsWith("#") }

    private fun hls(
        name: String,
        seconds: Int,
        size: String = "320x180",
        source: String = "testsrc2=s=$size:r=25",
        tone: Int = 440,
        video: Boolean = true,
        audio: Boolean = true,
        extra: List<String> = emptyList()
    ) {
        val out = File(dir, name).apply { mkdirs() }
        val args = mutableListOf(ffmpeg!!.path, "-y", "-v", "error")
        if (video) args += listOf("-f", "lavfi", "-i", source)
        if (audio) args += listOf("-f", "lavfi", "-i", "sine=f=$tone:sample_rate=44100")
        args += listOf("-t", "$seconds")
        if (video) args += listOf("-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
            "-g", "50", "-keyint_min", "50", "-sc_threshold", "0")
        if (audio) args += listOf("-c:a", "aac", "-b:a", "64k")
        args += listOf("-f", "hls", "-hls_time", "2", "-hls_playlist_type", "vod",
            "-hls_segment_filename", File(out, if ("single_file" in extra) "all.ts" else if ("fmp4" in extra) "seg%03d.m4s" else "seg%03d.ts").path)
        args += extra
        args += File(out, "index.m3u8").path
        run(args, cwd = out) // init.mp4 de fMP4 se escribe relativo a la carpeta de trabajo
    }

    fun run(args: List<String>, cwd: File? = null): String {
        val p = ProcessBuilder(args).directory(cwd).redirectErrorStream(true).start()
        val output = p.inputStream.bufferedReader().readText()
        check(p.waitFor(120, TimeUnit.SECONDS)) { "timeout: ${args.joinToString(" ")}" }
        check(p.exitValue() == 0) { "falló ${args.first()}: $output" }
        return output
    }

    /** Decodifica entero con ffmpeg y devuelve los errores que reporta (vacío = limpio). */
    fun decodeErrors(file: File): List<String> {
        val p = ProcessBuilder(ffmpeg!!.path, "-v", "error", "-i", file.path, "-f", "null", "-")
            .redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readLines()
        p.waitFor(120, TimeUnit.SECONDS)
        return out.filter { it.isNotBlank() }
    }

    /** "codec_type:codec_name" de cada pista según ffprobe, y la duración. */
    fun probe(file: File): Pair<List<String>, Double> {
        val out = run(listOf(ffprobe!!.path, "-v", "error", "-show_entries", "stream=codec_type,codec_name:format=duration",
            "-of", "csv=p=0", file.path)).lines().map { it.trim() }.filter { it.isNotEmpty() }
        val streams = out.filter { it.contains(',') }.map { it.split(',').let { (n, t) -> "$t:$n" } }
        val duration = out.lastOrNull { !it.contains(',') }?.toDoubleOrNull() ?: 0.0
        return streams to duration
    }

    private fun findTool(name: String): File? {
        val exe = if (System.getProperty("os.name").orEmpty().startsWith("Windows")) "$name.exe" else name
        System.getenv(name.uppercase())?.let { File(it) }?.takeIf { it.isFile }?.let { return it }
        System.getenv("PATH").orEmpty().split(File.pathSeparator).map { File(it, exe) }.firstOrNull { it.isFile }?.let { return it }
        val winget = File(System.getenv("LOCALAPPDATA").orEmpty(), "Microsoft/WinGet/Packages")
        return winget.listFiles { f -> f.name.startsWith("Gyan.FFmpeg") }?.firstNotNullOfOrNull { pkg ->
            pkg.walkTopDown().firstOrNull { it.name == exe }
        }
    }
}
