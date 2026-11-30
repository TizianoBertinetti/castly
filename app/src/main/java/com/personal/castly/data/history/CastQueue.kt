package com.personal.castly.data.history

import com.personal.castly.core.sniffer.VideoUrl
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Videos para mandar después del actual: cuando el TV termina uno, sigue con el próximo. Vive en
 * memoria (una cola es de esta sentada, no de la semana que viene).
 */
object CastQueue {

    private const val MAX_ITEMS = 30

    private val _items = MutableStateFlow<List<VideoUrl>>(emptyList())
    val items: StateFlow<List<VideoUrl>> = _items.asStateFlow()

    /** @return cuántos quedan en la cola, o -1 si ya estaba (misma página o stream). */
    fun add(video: VideoUrl): Int {
        var size = -1
        _items.update { current ->
            val repeated = current.any { (video.pageUrl != null && it.pageUrl == video.pageUrl) || it.url == video.url }
            if (repeated || current.size >= MAX_ITEMS) current else (current + video).also { size = it.size }
        }
        return size
    }

    /** Por el video y no por la posición: si la cola cambió mientras tanto, no se saca otro (C-8). */
    fun remove(video: VideoUrl) {
        _items.update { current -> current.filterNot { it.url == video.url } }
    }

    fun clear() {
        _items.value = emptyList()
    }

    /** El próximo, sacándolo de la cola; null si no hay. */
    fun next(): VideoUrl? {
        var first: VideoUrl? = null
        _items.update { current ->
            first = current.firstOrNull()
            current.drop(1)
        }
        return first
    }
}
