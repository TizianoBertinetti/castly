package com.personal.castly

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.personal.castly.cast.CastManager
import com.personal.castly.cast.FakeRenderer
import com.personal.castly.core.stream.LocalMediaReader
import com.personal.castly.core.stream.MediaStreamServer
import com.personal.castly.core.stream.convert.Conversion
import com.personal.castly.core.stream.convert.ConvertMode
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.data.settings.AppSettings
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * El recorrido de una persona: abre una página, Castly encuentra el video, toca «Enviar al TV»,
 * elige la tele y la tele lo recibe. La página y la TV son de prueba; el resto es la app de verdad.
 *
 * Castly no manda videos que vienen de la red local, así que la página sale por una dirección
 * reservada para ejemplos. Antes hay que dársela al emulador: `python tools/prueba_completa.py` lo hace.
 */
@RunWith(AndroidJUnit4::class)
class FullJourneyInstrumentedTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var site: Site
    private lateinit var tv: FakeRenderer
    private val received = File(context.cacheDir, "recibido-por-la-tv.ts")

    @Before
    fun prepare() {
        val opened = runCatching { Site(InetAddress.getByName(PUBLIC_ADDRESS)) }.getOrNull()
        assumeTrue("Falta la dirección de prueba: usar tools/prueba_completa.py", opened != null)
        site = opened!!
        tv = FakeRenderer(InetAddress.getByName(MediaStreamServer.localIpAddress()))
        tv.onPlay = ::watch
        received.delete()
        AppSettings.setOnboardingCompleted()
        AppSettings.setCastToLastTv(false) // que haya que elegirla de la lista
        AppSettings.rememberTv(tv.device.locationUrl)
        AppSettings.setConversionFor(tv.device.locationUrl, Conversion.NONE)
        CastManager.dismissFailure()
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, "android.permission.POST_NOTIFICATIONS")
    }

    @After
    fun finish() {
        CastManager.stop()
        if (::tv.isInitialized) tv.close()
        if (::site.isInitialized) site.close()
    }

    /** La TV baja el video entero y dice que lo está pasando. */
    private fun watch(uri: String) {
        runCatching {
            val connection = URL(uri).openConnection() as HttpURLConnection
            connection.inputStream.use { input ->
                received.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        tv.state = "PLAYING"
                    }
                }
            }
            watched = true
        }.onFailure { failure = it }
    }

    @Volatile private var watched = false
    @Volatile private var failure: Throwable? = null

    private fun sendFromPage(page: String) {
        context.startActivity(
            Intent(context, MainActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, "http://$PUBLIC_ADDRESS:${site.port}/$page")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        )
        tap("Enviar al TV")
        tap("[TV] Falso")
        waitFor("que la TV reciba el video entero; pidió ${tv.actions()}, error $failure") { watched || failure != null }
        assertEquals(null, failure)
    }

    @Test
    fun unaPaginaConHlsLlegaALaTele() {
        sendFromPage("comun.html")
        assertEquals(listOf("audio/mpeg", "video/avc"), formats())
        assertTrue(CastManager.sessionState.value.isCasting)
        assertEquals("[TV] Falso", CastManager.sessionState.value.deviceName)
    }

    @Test
    fun siguienteAbreLaPaginaDelProximoCapituloYLoManda() {
        sendFromPage("serie-prueba-1x01.html")
        waitFor("que Castly encuentre el próximo capítulo") { CastManager.sessionState.value.hasNextEpisode }
        watched = false
        CastManager.playNext()
        waitFor("que la TV reciba el capítulo 2; pidió ${tv.actions()}, error $failure", 60_000) { watched || failure != null }
        assertEquals(null, failure)
        assertTrue("serie-prueba-1x02.html" in site.requests)
        assertTrue(CastManager.sessionState.value.videoTitle.orEmpty().contains("1x02"))
    }

    @Test
    fun unH265LlegaConvertidoYConSubtitulos() {
        AppSettings.setConversionFor(tv.device.locationUrl, Conversion(ConvertMode.ALL, burnSubtitles = true))
        sendFromPage("h265.html")
        assertEquals(listOf("video/avc"), formats())
        val retriever = MediaMetadataRetriever().apply { setDataSource(received.path) }
        val with = whiteBelow(retriever.getFrameAtTime(2_000_000, MediaMetadataRetriever.OPTION_CLOSEST)!!)
        val without = whiteBelow(retriever.getFrameAtTime(100_000, MediaMetadataRetriever.OPTION_CLOSEST)!!)
        retriever.release()
        assertTrue("con subtítulo: $with, sin: $without", with > without + 400)
    }

    @Test
    fun unCanalEnVivoMuestraSusSubtitulos() {
        AppSettings.setConversionFor(tv.device.locationUrl, Conversion(burnSubtitles = true))
        sendFromPage("vivo.html")
        val retriever = MediaMetadataRetriever().apply { setDataSource(received.path) }
        val white = whiteBelow(retriever.getFrameAtTime(3_000_000, MediaMetadataRetriever.OPTION_CLOSEST)!!)
        retriever.release()
        assertTrue("blanco abajo: $white; se pidió ${site.requests}", white > 400)
        assertTrue(site.requests.contains("vivo_0.vtt"))
    }

    @Test
    fun unArchivoDelCelularSeConvierteYPermiteSaltar() {
        AppSettings.setConversionFor(tv.device.locationUrl, Conversion(ConvertMode.AUDIO))
        val file = File(context.externalCacheDir, "video del celular.mkv")
        instrumentation.context.assets.open("conversion/h264_vorbis.mkv").use { input -> file.outputStream().use { input.copyTo(it) } }
        runBlocking { CastManager.castTo(tv.device, VideoUrl(Uri.fromFile(file).toString(), StreamType.UNKNOWN, title = "Del celular")) }
        waitFor("el archivo; error $failure") { watched }
        assertEquals(listOf("audio/mp4a-latm", "video/avc"), formats())
        val first = tv.uri
        waitFor("que se pueda saltar") { CastManager.sessionState.value.let { it.canSeek && it.durationMs in 3_900..4_100 } }

        watched = false
        CastManager.seekTo(2_500)
        waitFor("el video desde el salto; error $failure") { watched && tv.uri != first }
        val extractor = MediaExtractor().apply { setDataSource(received.path) }
        val video = (0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == "video/avc" }
        extractor.selectTrack(video)
        var frames = 1
        while (extractor.advance()) frames++
        extractor.release()
        assertTrue("$frames cuadros desde el segundo 2", frames in 50..70)
    }

    @Test
    fun soloSeLeenLosSubtitulosBajados() {
        val folder = LocalMediaReader.subtitleFolder(context).apply { mkdirs() }
        val text = "1\n00:00:01,000 --> 00:00:02,000\nhola\n"
        val good = File(folder, "1.srt").apply { writeText(text) }
        val other = File(context.filesDir, "otro.srt").apply { writeText(text) }
        assertEquals("hola", LocalMediaReader.readSubtitleCues(context, Uri.fromFile(good).toString())!!.single().text)
        assertEquals(null, LocalMediaReader.readSubtitleCues(context, Uri.fromFile(other).toString()))
        assertEquals(null, LocalMediaReader.readSubtitleCues(context, "file://${folder.path}/../otro.srt"))
        other.delete()
        good.delete()
    }

    private fun formats(): List<String> {
        val extractor = MediaExtractor()
        extractor.setDataSource(received.path)
        val mimes = (0 until extractor.trackCount).map { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!! }
        extractor.release()
        return mimes.sorted()
    }

    private fun whiteBelow(bitmap: Bitmap): Int {
        var count = 0
        for (y in bitmap.height * 80 / 100 until bitmap.height * 96 / 100) for (x in bitmap.width / 4 until bitmap.width * 3 / 4) {
            val c = bitmap.getPixel(x, y)
            if (Color.red(c) > 235 && Color.green(c) > 235 && Color.blue(c) > 235) count++
        }
        return count
    }

    private fun waitFor(what: String, timeoutMs: Long = 20_000, ready: () -> Boolean) {
        val limit = SystemClock.uptimeMillis() + timeoutMs
        while (!ready()) {
            assertTrue("Se esperaba $what. En pantalla: ${texts(root())}", SystemClock.uptimeMillis() < limit)
            SystemClock.sleep(200)
        }
    }

    private fun root(): AccessibilityNodeInfo? = instrumentation.uiAutomation.rootInActiveWindow

    private fun texts(node: AccessibilityNodeInfo?): List<String> = if (node == null) emptyList() else
        listOfNotNull(node.text?.toString()) + (0 until node.childCount).flatMap { texts(node.getChild(it)) }

    private fun find(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.text?.contains(text) == true) return node
        return (0 until node.childCount).firstNotNullOfOrNull { find(node.getChild(it), text) }
    }

    /** Toca el botón que dice [text], esperando a que aparezca. */
    private fun tap(text: String) {
        var target: AccessibilityNodeInfo? = null
        waitFor("«$text»") {
            target = generateSequence(find(root(), text)) { it.parent }.firstOrNull { it.isClickable && it.isEnabled }
            target != null
        }
        assertNotNull(target)
        assertTrue(target!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    /** Una página de internet con un video, como las que visita la gente. */
    private inner class Site(address: InetAddress) : AutoCloseable {
        private val server = ServerSocket(0, 50, address)
        val port: Int get() = server.localPort
        val requests = CopyOnWriteArrayList<String>()

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) {
                        socket.use { s ->
                            val reader = s.getInputStream().bufferedReader()
                            val path = (reader.readLine() ?: return@use).split(' ').getOrElse(1) { "/" }.substringBefore('?').trimStart('/')
                            while (!reader.readLine().isNullOrEmpty()) Unit
                            requests += path
                            val (type, body) = answer(path) ?: ("text/plain" to null)
                            val head = "HTTP/1.1 ${if (body == null) "404 No" else "200 OK"}\r\nContent-Type: $type\r\n" +
                                "Content-Length: ${body?.size ?: 0}\r\nConnection: close\r\n\r\n"
                            runCatching { s.getOutputStream().apply { write(head.toByteArray()); body?.let(::write); flush() } }
                        }
                    }
                }
            }
        }

        private fun answer(path: String): Pair<String, ByteArray?>? = when (path) {
            "comun.html" -> "text/html" to page("Película de prueba", "ts.m3u8", "")
            "h265.html" -> "text/html" to page("Serie de prueba 1x01", "hevc.m3u8", "<track kind='subtitles' srclang='es' label='Español' src='subtitulos.vtt' default>")
            "serie-prueba-1x01.html" -> "text/html" to page("Serie 1x01", "ts.m3u8", "", "<a href='serie-prueba-1x02.html'>Siguiente episodio</a>")
            "serie-prueba-1x02.html" -> "text/html" to page("Serie 1x02", "ts.m3u8?capitulo=2", "")
            "vivo.html" -> "text/html" to page("Canal de prueba", "vivo.m3u8", "")
            "vivo.m3u8" -> "application/vnd.apple.mpegurl" to ("#EXTM3U\n#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"s\",NAME=\"Español\",LANGUAGE=\"es\"," +
                "DEFAULT=YES,URI=\"vivo_subs.m3u8\"\n#EXT-X-STREAM-INF:BANDWIDTH=500000,RESOLUTION=640x360,SUBTITLES=\"s\"\nvivo_video.m3u8\n").toByteArray()
            // Sigue abierto un rato y después el canal termina
            "vivo_video.m3u8" -> "application/vnd.apple.mpegurl" to live((0..3).map { "ts_$it.ts" }, ended = requests.count { it == path } > 3)
            "vivo_subs.m3u8" -> "application/vnd.apple.mpegurl" to live(listOf("vivo_0.vtt"), ended = false)
            "vivo_0.vtt" -> "text/vtt" to "WEBVTT\nX-TIMESTAMP-MAP=LOCAL:00:00:00.000,MPEGTS:0\n\n00:00.000 --> 00:30.000\nMMMM MMMM\nMMMM MMMM\n".toByteArray()
            else -> {
                val type = when (path.substringAfterLast('.')) {
                    "m3u8" -> "application/vnd.apple.mpegurl"
                    "vtt" -> "text/vtt"
                    "ts" -> "video/mp2t"
                    else -> "video/mp4"
                }
                runCatching { instrumentation.context.assets.open("conversion/$path").use { it.readBytes() } }.getOrNull()?.let { type to it }
            }
        }

        private fun live(files: List<String>, ended: Boolean) = ("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:0\n" +
            files.joinToString("") { "#EXTINF:1.0,\n$it\n" } + if (ended) "#EXT-X-ENDLIST\n" else "").toByteArray()

        private fun page(title: String, video: String, track: String, links: String = "") =
            ("<html><head><meta charset='utf-8'><title>$title</title></head><body><h1>$title</h1>$links<video controls>$track</video><script>" +
                "fetch('$video'); ${if (track.isEmpty()) "" else "fetch('subtitulos.vtt');"}</script></body></html>").toByteArray()

        override fun close() = server.close()
    }

    private companion object {
        /** Del rango reservado para documentación (RFC 5737): nadie la usa en internet. */
        const val PUBLIC_ADDRESS = "198.51.100.7"
    }
}
