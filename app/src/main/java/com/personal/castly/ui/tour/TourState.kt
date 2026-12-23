package com.personal.castly.ui.tour

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Rect
import com.personal.castly.data.settings.AppSettings

/** Pasos de la visita guiada, en orden. Cada uno señala un control real de la app. */
enum class TourStep { WIFI, SEARCH, PLAY, SEND, REMOTE, SOURCES }

/** Controles que la visita puede señalar. */
enum class TourTarget { SEARCH, SOURCES, HOME_BUTTON, SEND, MINI_PLAYER }

/** Lo que está pasando en la app: con esto la visita avanza sola cuando el usuario hace el paso. */
data class TourSeen(
    val browserOpen: Boolean = false,
    val videoFound: Boolean = false,
    val casting: Boolean = false,
    val barTapped: Boolean = false
)

/** Paso que corresponde ahora. WIFI y SOURCES solo avanzan con su botón. */
fun tourAdvance(step: TourStep, seen: TourSeen): TourStep = when (step) {
    TourStep.WIFI, TourStep.SOURCES -> step
    TourStep.SEARCH -> if (seen.browserOpen) TourStep.PLAY else step
    TourStep.PLAY -> when {
        seen.casting -> TourStep.REMOTE
        !seen.browserOpen -> TourStep.SEARCH
        seen.videoFound -> TourStep.SEND
        else -> step
    }
    TourStep.SEND -> when {
        seen.casting -> TourStep.REMOTE
        !seen.browserOpen -> TourStep.SEARCH
        !seen.videoFound -> TourStep.PLAY
        else -> step
    }
    TourStep.REMOTE -> when {
        seen.barTapped -> TourStep.SOURCES
        // El envío falló o se cortó: se vuelve a mostrar cómo mandarlo
        !seen.casting -> if (seen.browserOpen) TourStep.PLAY else TourStep.SEARCH
        else -> step
    }
}

/** Siguiente paso al tocar «Saltar este paso». Sin video o sin TV no se puede señalar lo que sigue. */
fun tourSkip(step: TourStep): TourStep? = when (step) {
    TourStep.WIFI -> TourStep.SEARCH
    TourStep.SOURCES -> null
    else -> TourStep.SOURCES
}

@Stable
class TourState(private val onCompleted: () -> Unit = { AppSettings.setOnboardingCompleted(true) }) {
    var step by mutableStateOf<TourStep?>(null)
        private set

    /**
     * Si ya tocó la barra del envío. No alcanza con que el control remoto esté abierto:
     * se abre solo al enviar, y hay que mostrar cómo volver a él.
     */
    var barTapped by mutableStateOf(false)
        private set

    /** Lo avisa el navegador cuando la página actual tiene un video. */
    var videoFound by mutableStateOf(false)

    val targets = mutableStateMapOf<TourTarget, Rect>()

    fun onBarTapped() {
        if (step == TourStep.REMOTE) barTapped = true
    }

    fun start() {
        barTapped = false
        step = TourStep.WIFI
    }

    fun restore(saved: TourStep?) {
        step = saved
    }

    fun finish() {
        step = null
        onCompleted()
    }

    fun next() {
        val following = step?.let(::tourSkip)
        if (following == null) finish() else step = following
    }

    fun update(seen: TourSeen) {
        val current = step ?: return
        val following = tourAdvance(current, seen)
        // Desde que abre el navegador ya sabe usarla: si cierra la app no empieza de cero
        if (current == TourStep.SEARCH && following != current) onCompleted()
        step = following
    }
}

val LocalTour = staticCompositionLocalOf { TourState() }
