package com.personal.castly.ui.browser

import com.personal.castly.core.sniffer.SubtitleTrack
import java.util.UUID

/** Resumen inmutable de una pestaña abierta para mostrar en la barra y en la hoja de pestañas. */
data class BrowserTabSummary(
    val id: String,
    val url: String,
    val title: String,
    val isLoading: Boolean,
    val desktopMode: Boolean,
    val videoCount: Int,
    val isActive: Boolean
)

internal class BrowserTabRecord(
    val id: String,
    var url: String,
    var title: String = "",
    var isLoading: Boolean = false,
    var loadingProgress: Int = 0,
    var canGoBack: Boolean = false,
    var canGoForward: Boolean = false,
    var desktopMode: Boolean = false,
    var resolving: Boolean = false,
    var resolvedPage: String? = null,
    var unsupportedWarnedPage: String? = null,
    /** (página del capítulo, página del próximo): solo vale mientras la pestaña siga en la primera. */
    var nextEpisode: Pair<String, String>? = null,
    val catalog: DetectedVideoCatalog = DetectedVideoCatalog(),
    val pageSubtitles: LinkedHashMap<String, SubtitleTrack> = LinkedHashMap()
)

internal sealed class TabCloseOutcome {
    data class Switched(val closedId: String, val newActiveId: String) : TabCloseOutcome()
    data class ClosedLast(val closedId: String) : TabCloseOutcome()
    data object NotFound : TabCloseOutcome()
}

/** Coordina múltiples pestañas del navegador (hasta [MAX_TABS]) manteniendo aislado el estado de cada una. */
internal class BrowserTabManager(
    private val idGenerator: () -> String = { UUID.randomUUID().toString() }
) {
    private val records = ArrayList<BrowserTabRecord>()
    var activeId: String = ""
        private set

    fun count(): Int = records.size

    fun ensureInitialTab(initialUrl: String): BrowserTabRecord {
        activeTabOrNull()?.let { return it }
        records.firstOrNull()?.let { first ->
            activeId = first.id
            return first
        }
        return BrowserTabRecord(id = idGenerator(), url = initialUrl).also { created ->
            records += created
            activeId = created.id
        }
    }

    fun openTab(initialUrl: String, desktopMode: Boolean = false, select: Boolean = true): BrowserTabRecord? {
        if (records.size >= MAX_TABS) return null
        val created = BrowserTabRecord(id = idGenerator(), url = initialUrl, desktopMode = desktopMode)
        records += created
        if (select || activeId.isEmpty()) activeId = created.id
        return created
    }

    fun selectTab(tabId: String): Boolean {
        if (records.none { it.id == tabId }) return false
        activeId = tabId
        return true
    }

    fun closeTab(tabId: String): TabCloseOutcome {
        val idx = records.indexOfFirst { it.id == tabId }
        if (idx < 0) return TabCloseOutcome.NotFound
        records.removeAt(idx)
        if (records.isEmpty()) {
            activeId = ""
            return TabCloseOutcome.ClosedLast(tabId)
        }
        if (activeId == tabId) {
            activeId = records[minOf(idx, records.lastIndex)].id
        }
        return TabCloseOutcome.Switched(tabId, activeId)
    }

    fun toggleDesktopMode(tabId: String): Boolean? {
        val tab = tab(tabId) ?: return null
        tab.desktopMode = !tab.desktopMode
        return tab.desktopMode
    }

    fun tab(tabId: String): BrowserTabRecord? = records.firstOrNull { it.id == tabId }

    fun activeTabOrNull(): BrowserTabRecord? = records.firstOrNull { it.id == activeId }

    fun summaries(): List<BrowserTabSummary> = records.map { tab ->
        BrowserTabSummary(
            id = tab.id,
            url = tab.url,
            title = tab.title,
            isLoading = tab.isLoading,
            desktopMode = tab.desktopMode,
            videoCount = tab.catalog.videos.size,
            isActive = tab.id == activeId
        )
    }

    companion object {
        const val MAX_TABS = 6
    }
}
