package com.personal.castly.ui.home

import java.time.LocalDate
import kotlin.random.Random

/** Los mensajitos del encabezado: uno distinto cada vez que se abre la app (la edición pública no tiene fechas especiales). */
object Splashes {

    val messages = listOf(
        "¡Del celu a la tele!",
        "¡Sin cables!",
        "¡Elegí y mandá!",
        "¡Pantalla grande!",
        "¡Con pochoclos!",
        "¡A la tele!",
    )

    fun specialFor(date: LocalDate): String? = null

    fun pick(date: LocalDate = LocalDate.now(), random: Random = Random.Default): String =
        specialFor(date) ?: messages[random.nextInt(messages.size)]

    /** Otro mensaje distinto al actual (al tocarlo). */
    fun next(current: String, date: LocalDate = LocalDate.now(), random: Random = Random.Default): String {
        specialFor(date)?.let { return it }
        val others = messages.filter { it != current }
        return others[random.nextInt(others.size)]
    }
}