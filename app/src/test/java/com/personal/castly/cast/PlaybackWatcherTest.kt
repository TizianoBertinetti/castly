package com.personal.castly.cast

import com.personal.castly.cast.PlaybackWatcher.Sample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackWatcherTest {

    private val me = "192.168.0.10"
    private val ownUri = "http://192.168.0.10:46000/stream.ts?id=ab12cd34&t=1"

    /** Le pasa al vigilante una muestra por segundo y devuelve el primer veredicto (y en qué segundo). */
    private fun PlaybackWatcher.run(vararg steps: Pair<Int, Sample>): Pair<Int, String>? {
        restart(0)
        var second = 0
        for ((count, sample) in steps) repeat(count) {
            second++
            check(second * 1000L, sample, me)?.let { return second to it }
        }
        return null
    }

    @Test
    fun normalPlaybackKeepsGoing() {
        assertNull(PlaybackWatcher().run(
            3 to Sample("TRANSITIONING"),
            60 to Sample("PLAYING", "OK", ownUri),
            10 to Sample("PAUSED_PLAYBACK", "OK", ownUri),
            10 to Sample("PLAYING", "OK", ownUri)
        ))
    }

    @Test
    fun tvThatNeverAsksForTheVideoIsReportedAfter30Seconds() {
        // El Philips 43PFG5102 acepta, queda en TRANSITIONING y no pide nada: antes se esperaban 90 s
        val verdict = PlaybackWatcher().run(60 to Sample("TRANSITIONING", tvAsked = false))
        assertEquals(30 to PlaybackWatcher.NEVER_REQUESTED, verdict)
    }

    @Test
    fun aTvThatAskedForTheVideoGetsTheFullLoadingTime() {
        assertNull(PlaybackWatcher().run(80 to Sample("TRANSITIONING", tvAsked = true)))
        assertNull("si no se sabe, tampoco se apura", PlaybackWatcher().run(80 to Sample("TRANSITIONING")))
    }

    @Test
    fun aTvThatAsksLateIsNotCutOff() {
        assertNull(PlaybackWatcher().run(20 to Sample("TRANSITIONING", tvAsked = false), 60 to Sample("PLAYING", "OK", ownUri, tvAsked = true)))
    }

    @Test
    fun tvThatStopsAnswersIsLost() {
        val verdict = PlaybackWatcher().run(5 to Sample("PLAYING"), 30 to Sample(null))
        assertEquals(5 + 15 to PlaybackWatcher.LOST, verdict)
    }

    /** Con el Wi-Fi flojo del Philips 43PFG5102 las consultas fallaban mientras la película seguía en el TV. */
    @Test
    fun tvStillDownloadingTheVideoIsNotLost() {
        assertNull(PlaybackWatcher().run(5 to Sample("PLAYING"), 60 to Sample(null, tvReceiving = true)))
    }

    @Test
    fun tvThatStopsDownloadingAndAnsweringIsLost() {
        val verdict = PlaybackWatcher().run(5 to Sample("PLAYING"), 20 to Sample(null, tvReceiving = true), 30 to Sample(null))
        assertEquals(5 + 20 + 15 to PlaybackWatcher.LOST, verdict)
    }

    @Test
    fun aTvLeftIdleWithoutPlayingIsWorthASecondTry() {
        val reason = PlaybackWatcher.COULD_NOT_PLAY
        assertTrue(PlaybackWatcher.worthResending(reason, Sample("STOPPED", "OK")))
        assertTrue(PlaybackWatcher.worthResending(reason, Sample("NO_MEDIA_PRESENT")))
        assertFalse("con error, repetir no cambia nada", PlaybackWatcher.worthResending(reason, Sample("STOPPED", "ERROR_OCCURRED")))
        assertFalse("sigue cargando: no está libre", PlaybackWatcher.worthResending(reason, Sample("TRANSITIONING")))
        assertFalse("un TV que no pidió el video queda trabado", PlaybackWatcher.worthResending(PlaybackWatcher.NEVER_REQUESTED, Sample("TRANSITIONING")))
        assertFalse(PlaybackWatcher.worthResending(PlaybackWatcher.STOPPED_ON_TV, Sample("STOPPED")))
    }

    @Test
    fun aFewMissedAnswersAreTolerated() {
        assertNull(PlaybackWatcher().run(5 to Sample("PLAYING"), 10 to Sample(null), 30 to Sample("PLAYING")))
    }

    @Test
    fun stoppedAfterPlayingEndsTheSession() {
        val verdict = PlaybackWatcher().run(10 to Sample("PLAYING"), 10 to Sample("STOPPED"))
        assertEquals(10 + 4 to PlaybackWatcher.STOPPED_ON_TV, verdict)
    }

    @Test
    fun errorAfterPlayingIsReportedAsAnError() {
        val verdict = PlaybackWatcher().run(10 to Sample("PLAYING"), 10 to Sample("STOPPED", "ERROR_OCCURRED"))
        assertEquals(PlaybackWatcher.TV_ERROR, verdict?.second)
    }

    @Test
    fun tvThatNeverStartsIsReported() {
        // Algunos TVs pasan unos segundos por STOPPED antes de arrancar: eso no es un error
        assertNull(PlaybackWatcher().run(8 to Sample("STOPPED"), 30 to Sample("PLAYING")))
        val verdict = PlaybackWatcher().run(2 to Sample("TRANSITIONING"), 40 to Sample("STOPPED"))
        assertEquals(PlaybackWatcher.COULD_NOT_PLAY, verdict?.second)
    }

    @Test
    fun errorBeforeStartingIsReportedQuickly() {
        val verdict = PlaybackWatcher().run(2 to Sample("TRANSITIONING"), 10 to Sample("STOPPED", "ERROR_OCCURRED"))
        assertEquals(2 + 4 to PlaybackWatcher.COULD_NOT_PLAY, verdict)
    }

    @Test
    fun endlessLoadingGivesUp() {
        val verdict = PlaybackWatcher().run(200 to Sample("TRANSITIONING"))
        assertEquals(90 to PlaybackWatcher.COULD_NOT_PLAY, verdict)
    }

    @Test
    fun anotherAppTakingTheTvEndsTheSession() {
        val other = "http://192.168.0.55:8080/peli.mp4"
        val verdict = PlaybackWatcher().run(10 to Sample("PLAYING", "OK", ownUri), 10 to Sample("PLAYING", "OK", other))
        assertEquals(PlaybackWatcher.OTHER_CONTENT, verdict?.second)
    }

    @Test
    fun ownUriReportedWithoutQueryIsStillOurs() {
        assertNull(PlaybackWatcher().run(30 to Sample("PLAYING", "OK", "http://192.168.0.10:46000/stream.ts")))
    }

    @Test
    fun restartAfterSeekWaitsForPlaybackAgain() {
        val watcher = PlaybackWatcher()
        watcher.run(10 to Sample("PLAYING"))
        // Seek de HLS: el TV recarga y pasa por STOPPED unos segundos; no es "dejó de reproducir"
        watcher.restart(100_000)
        for (s in 1..8) assertNull(watcher.check(100_000L + s * 1000, Sample("STOPPED"), me))
        assertNull(watcher.check(109_000, Sample("PLAYING"), me))
    }
}
