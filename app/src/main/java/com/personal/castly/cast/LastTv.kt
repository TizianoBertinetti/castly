package com.personal.castly.cast

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * La TV elegida en este uso de la app: el botón de enviar va directo a ella. Vence a los 30 minutos
 * sin usarla (mientras se mira algo en ella no corre el tiempo) y se olvida al cerrar la app, así al
 * otro día no manda sin preguntar a la tele del otro cuarto. La lista de TVs conocidas para
 * encontrarlas rápido (AppSettings.knownTvLocations) sigue guardada aparte.
 */
object LastTv {

    const val TTL_MS = 30 * 60_000L

    data class Chosen(val location: String, val name: String)

    /** Reloj monotónico en ms; reemplazable en los tests. */
    internal var clock: () -> Long = { System.nanoTime() / 1_000_000 }

    @Volatile private var usedAt = 0L
    private val _chosen = MutableStateFlow<Chosen?>(null)

    /** La TV vigente (sin revisar si venció: para mostrar; para usar, [current]). */
    val chosen: StateFlow<Chosen?> = _chosen.asStateFlow()

    /** Se eligió o se le mandó algo a esa TV: vuelve a contar los 30 minutos. */
    fun use(location: String, name: String) {
        usedAt = clock()
        _chosen.value = Chosen(location, name)
    }

    /** Sigue en uso (se está mirando algo en ella): el plazo empieza a contar recién al terminar. */
    fun touch() {
        if (_chosen.value != null) usedAt = clock()
    }

    /** La TV vigente, o null si no hay o ya pasaron los 30 minutos (y entonces se olvida). */
    fun current(): Chosen? {
        val chosen = _chosen.value ?: return null
        if (clock() - usedAt > TTL_MS) {
            forget()
            return null
        }
        return chosen
    }

    fun forget() {
        _chosen.value = null
    }
}
