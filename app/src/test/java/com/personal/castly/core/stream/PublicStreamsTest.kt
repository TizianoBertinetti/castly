package com.personal.castly.core.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Contra videos de prueba públicos (Shaka, DASH-IF, Apple). Con internet: `CASTLY_PUBLIC_STREAMS=1`. */
class PublicStreamsTest {

    private val upstream = UpstreamClient(publicOnly = true)
    private val headers = mapOf("User-Agent" to "Mozilla/5.0")

    @Before
    fun optIn() = assumeTrue(System.getenv("CASTLY_PUBLIC_STREAMS") == "1")

    private fun check(url: String): StreamOptions {
        val options = HlsStreamer(upstream).options(url, headers)
        println("== $url\n   audio: ${options.audios.map { "${it.key}=${it.label}" }}\n   subs: ${options.subtitles.map { it.label }}")
        options.subtitles.take(1).forEach { sub ->
            val t = System.nanoTime()
            val cues = SubtitleLoader(upstream).load(sub.url, headers)
            println("   ${sub.label}: ${cues?.size} en ${(System.nanoTime() - t) / 1_000_000} ms, ${cues?.take(2)} ... ${cues?.lastOrNull()}, idioma ${cues?.let(TrackLanguage::guess)}")
        }
        return options
    }

    @Test
    fun `WebVTT adentro de MP4 con un solo archivo`() {
        val options = check("https://storage.googleapis.com/shaka-demo-assets/angel-one/dash.mpd")
        assertEquals(4, options.subtitles.size)
        val en = options.subtitles.first { it.language == "en" }
        assertTrue((SubtitleLoader(upstream).load(en.url, headers)?.size ?: 0) > 5)
        assertTrue(options.audios.any { it.label == "Español" })
    }

    @Test
    fun `TTML adentro de MP4 en pedazos`() {
        val options = check("https://livesim2.dashif.org/vod/testpic_2s/multi_subs.mpd")
        assertTrue((SubtitleLoader(upstream).load(options.subtitles.first().url, headers)?.size ?: 0) > 5)
    }

    @Test
    fun `TTML suelto`() {
        val options = check("https://dash.akamaized.net/akamai/test/caption_test/ElephantsDream/elephants_dream_480p_heaac5_1_https.mpd")
        assertTrue((SubtitleLoader(upstream).load(options.subtitles.first().url, headers)?.size ?: 0) > 5)
    }

    @Test
    fun `HLS con subtitulos en pedazos y audio Dolby`() {
        val url = "https://devstreaming-cdn.apple.com/videos/streaming/examples/bipbop_adv_example_hevc/master.m3u8"
        val options = check(url)
        assertTrue((SubtitleLoader(upstream).load(options.subtitles.first().url, headers)?.size ?: 0) > 5)
        val prepared = HlsStreamer(upstream).prepare(url, headers)
        assertTrue(prepared.variant.toString(), "mp4a" in prepared.variant!!.codecs!!)
        check("https://storage.googleapis.com/shaka-demo-assets/angel-one-hls/hls.m3u8")
    }
}
