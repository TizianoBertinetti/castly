package com.personal.castly.ui.home

import android.content.Context
import android.net.Uri
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.personal.castly.cast.CastManager
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.LocalMediaReader
import com.personal.castly.data.db.FavoriteCategory
import com.personal.castly.data.db.FavoriteEntity
import com.personal.castly.data.history.CastHistory
import com.personal.castly.data.history.CastHistoryEntry
import com.personal.castly.data.history.CastQueue
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.ui.cast.CastDeviceSheet
import com.personal.castly.ui.cast.CastQueueSheet
import com.personal.castly.ui.cast.ScreenMirrorSheet
import com.personal.castly.ui.cast.WebReceiverSheet
import com.personal.castly.ui.components.MAX_CONTENT_WIDTH
import com.personal.castly.ui.components.usesSideNavigation
import com.personal.castly.ui.iptv.IptvSheet
import com.personal.castly.ui.theme.Castly
import com.personal.castly.ui.tour.LocalTour
import com.personal.castly.ui.tour.TourStep
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Inicio: encabezado, barra para buscar o pegar un link y los sitios guardados.
 * @param onOpenUrl abre el navegador; null = página de inicio del buscador.
 */
@Composable
fun HomeScreen(
    onOpenUrl: (String?) -> Unit,
    onShowSnackbar: (String) -> Unit = {},
    viewModel: HomeViewModel = viewModel()
) {
    val favorites by viewModel.favorites.collectAsStateWithLifecycle()
    val hasAnyFavorite by viewModel.hasAnyFavorite.collectAsStateWithLifecycle()
    val selectedCategory by viewModel.selectedCategory.collectAsStateWithLifecycle()
    val recent by CastHistory.entries.collectAsStateWithLifecycle()
    val queue by CastQueue.items.collectAsStateWithLifecycle()
    val castSession by CastManager.sessionState.collectAsStateWithLifecycle()
    val webReceiverState by CastManager.webReceiverState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val dialogState = remember { HomeFavoriteDialogState() }
    val castState = remember(scope, onShowSnackbar) { HomeCastState(scope, onShowSnackbar) }
    val pickLocalVideo = rememberLocalVideoPicker(
        isCasting = castSession.isCasting,
        onCastSingle = castState::castDirectVideo,
        onShowSnackbar = onShowSnackbar,
        onOpenQueue = { castState.showQueueSheet = true }
    )

    val contentState = HomeContentState(favorites, selectedCategory, recent, queue, castSession.isCasting, castState.recastChecking)
    val contentCallbacks = HomeContentCallbacks(
        onOpenUrl = onOpenUrl,
        onOpenQueue = { castState.showQueueSheet = true },
        onPlayQueue = { castState.startSavedQueue(queue) },
        onRecast = { castState.recast(it) },
        onRecastFromStart = { castState.recast(it, fromStart = true) },
        onQueueRecent = castState::queueRecent,
        onSelectCategory = viewModel::selectCategory,
        onAddSite = { dialogState.showAddDialog = true },
        onEditSite = { dialogState.siteToEdit = it },
        onDeleteSite = { dialogState.siteToDelete = it }
    )

    val wide = usesSideNavigation()
    var roomForLabels by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { roomForLabels = with(density) { it.width.toDp() } >= 680.dp }
            .wrapContentWidth()
            .widthIn(max = MAX_CONTENT_WIDTH)
    ) {
        HomeHeader(
            isWebReceiverConnected = webReceiverState.connected != null,
            onOpenWebReceiver = { castState.showWebReceiverSheet = true },
            onPickLocalVideo = { pickLocalVideo.launch(arrayOf("video/*")) },
            onOpenIptv = { castState.showIptvSheet = true },
            onOpenScreenMirror = { castState.showScreenMirrorSheet = true },
            labeled = roomForLabels
        )
        if (castState.recastChecking) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().height(2.dp),
                color = MaterialTheme.colorScheme.primary
            )
        }
        when (hasAnyFavorite) {
            null -> SearchBar(
                onSubmit = { input -> AppSettings.resolveInput(input)?.let(onOpenUrl) },
                onOpenBrowser = { onOpenUrl(null) },
                modifier = Modifier
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            )
            false -> HomeEmptyFavoritesContent(contentState, contentCallbacks, Modifier.weight(1f))
            true -> HomeFavoritesGrid(contentState, wide, contentCallbacks, Modifier.weight(1f))
        }
    }

    HomeFavoriteDialogs(dialogState = dialogState, viewModel = viewModel)
    HomeCastSheets(castState = castState, isCasting = castSession.isCasting, queue = queue, onShowSnackbar = onShowSnackbar)
}

private class HomeFavoriteDialogState {
    var showAddDialog by mutableStateOf(false)
    var siteToEdit by mutableStateOf<FavoriteEntity?>(null)
    var siteToDelete by mutableStateOf<FavoriteEntity?>(null)
}

private class HomeCastState(
    private val scope: CoroutineScope,
    private val onShowSnackbar: (String) -> Unit
) {
    var recastPending by mutableStateOf<CastHistoryEntry?>(null)
    var recastFromStart by mutableStateOf(false)
    var queueStartPending by mutableStateOf<VideoUrl?>(null)
    var directVideoPending by mutableStateOf<VideoUrl?>(null)
    var recastChecking by mutableStateOf(false)
    var showIptvSheet by mutableStateOf(false)
    var showScreenMirrorSheet by mutableStateOf(false)
    var showWebReceiverSheet by mutableStateOf(false)
    var showQueueSheet by mutableStateOf(false)

    private val isBusy: Boolean
        get() = recastChecking || recastPending != null || queueStartPending != null || directVideoPending != null

    fun castDirectVideo(video: VideoUrl) {
        if (isBusy) return
        scope.launch {
            recastChecking = true
            try {
                val device = if (AppSettings.castToLastTv.value) withContext(Dispatchers.IO) { CastManager.lastTvIfReachable() } else null
                if (device == null) {
                    directVideoPending = video
                } else {
                    CastManager.startCast(device, video)
                    onShowSnackbar("Enviando a ${device.friendlyName}")
                }
            } finally {
                recastChecking = false
            }
        }
    }

    // Volver a mandar: directo a la última TV si está prendida; si no, elegir
    fun recast(entry: CastHistoryEntry, fromStart: Boolean = false) {
        if (isBusy) return
        scope.launch {
            recastChecking = true
            try {
                val device = if (AppSettings.castToLastTv.value) withContext(Dispatchers.IO) { CastManager.lastTvIfReachable() } else null
                if (device == null) {
                    recastPending = entry
                    recastFromStart = fromStart
                } else {
                    CastManager.startRecast(device, entry, fromStart)
                    onShowSnackbar("Enviando a ${device.friendlyName}")
                }
            } finally {
                recastChecking = false
            }
        }
    }

    fun startSavedQueue(queue: List<VideoUrl>, item: VideoUrl? = null) {
        val head = item ?: queue.firstOrNull() ?: return
        if (isBusy) return
        scope.launch {
            recastChecking = true
            try {
                val device = if (AppSettings.castToLastTv.value) withContext(Dispatchers.IO) { CastManager.lastTvIfReachable() } else null
                if (device == null) {
                    queueStartPending = head
                } else {
                    val popped = CastQueue.take(head) ?: return@launch
                    CastManager.startQueued(device, popped)
                    onShowSnackbar("Enviando a ${device.friendlyName}")
                }
            } finally {
                recastChecking = false
            }
        }
    }

    fun queueMessage(video: VideoUrl): String = when (val size = CastQueue.add(video)) {
        CastQueue.DUPLICATE -> "Ya está en la cola"
        CastQueue.FULL -> "La cola está llena (máximo ${CastQueue.MAX_ITEMS} videos)"
        else -> "Agregado a la cola ($size en espera)"
    }

    fun queueRecent(entry: CastHistoryEntry) {
        onShowSnackbar(queueMessage(entry.toVideoUrl()))
    }
}

@Composable
private fun rememberLocalVideoPicker(
    isCasting: Boolean,
    onCastSingle: (VideoUrl) -> Unit,
    onShowSnackbar: (String) -> Unit,
    onOpenQueue: () -> Unit
): ManagedActivityResultLauncher<Array<String>, List<Uri>> {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    return rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val (validVideos, unreadable) = withContext(Dispatchers.IO) {
                openLocalVideoUris(context, uris)
            }
            when {
                validVideos.isEmpty() -> {
                    onShowSnackbar(
                        if (uris.size == 1) "No se pudo abrir ese archivo de video"
                        else "No se pudieron abrir los archivos de video seleccionados"
                    )
                }
                uris.size == 1 -> onCastSingle(validVideos.first())
                else -> {
                    val batch = CastQueue.addAll(validVideos)
                    onShowSnackbar(formatMultiLocalQueueMessage(batch, unreadable))
                    if (batch.added > 0 && !isCasting) {
                        onOpenQueue()
                    }
                }
            }
        }
    }
}

private fun openLocalVideoUris(context: Context, uris: List<Uri>): Pair<List<VideoUrl>, Int> {
    val opened = ArrayList<VideoUrl>(uris.size)
    var failed = 0
    for (uri in uris) {
        LocalMediaReader.persistReadPermission(context, uri)
        val source = LocalMediaReader.openMediaSource(context, uri.toString())
        if (source == null) {
            failed++
        } else {
            opened += VideoUrl(
                url = uri.toString(),
                type = StreamType.MP4,
                title = source.displayName ?: "Video del teléfono"
            )
        }
    }
    return opened to failed
}

private data class HomeContentState(
    val favorites: List<FavoriteEntity>,
    val selectedCategory: FavoriteCategory?,
    val recent: List<CastHistoryEntry>,
    val queue: List<VideoUrl>,
    val isCasting: Boolean,
    val recastChecking: Boolean
)

private data class HomeContentCallbacks(
    val onOpenUrl: (String?) -> Unit,
    val onOpenQueue: () -> Unit,
    val onPlayQueue: () -> Unit,
    val onRecast: (CastHistoryEntry) -> Unit,
    val onRecastFromStart: (CastHistoryEntry) -> Unit,
    val onQueueRecent: (CastHistoryEntry) -> Unit,
    val onSelectCategory: (FavoriteCategory?) -> Unit,
    val onAddSite: () -> Unit,
    val onEditSite: (FavoriteEntity) -> Unit,
    val onDeleteSite: (FavoriteEntity) -> Unit
)

@Composable
private fun HomeEmptyFavoritesContent(
    state: HomeContentState,
    callbacks: HomeContentCallbacks,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
    ) {
        SearchBar(
            onSubmit = { input -> AppSettings.resolveInput(input)?.let(callbacks.onOpenUrl) },
            onOpenBrowser = { callbacks.onOpenUrl(null) },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
        )
        if (state.recent.isNotEmpty() || state.queue.isNotEmpty()) {
            ContinueWatchingHeader(
                hasRecent = state.recent.isNotEmpty(),
                queueCount = state.queue.size,
                isCasting = state.isCasting,
                busy = state.recastChecking,
                onOpenQueue = callbacks.onOpenQueue,
                onPlayQueue = callbacks.onPlayQueue,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
            )
        }
        if (state.recent.isNotEmpty()) {
            RecentCastsRow(
                entries = state.recent,
                onRecast = callbacks.onRecast,
                onRecastFromStart = callbacks.onRecastFromStart,
                onQueue = callbacks.onQueueRecent,
                onOpenPage = { entry -> entry.pageUrl?.let(callbacks.onOpenUrl) },
                onRemove = CastHistory::remove,
                showTitle = false
            )
        }
        EmptyFavorites(
            onOpenSearch = { callbacks.onOpenUrl(null) },
            onAdd = callbacks.onAddSite,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun HomeFavoritesGrid(
    state: HomeContentState,
    wide: Boolean,
    callbacks: HomeContentCallbacks,
    modifier: Modifier = Modifier
) {
    val grid = rememberLazyGridState()
    val tourStep = LocalTour.current.step
    LaunchedEffect(tourStep) { if (tourStep == TourStep.SEARCH) grid.scrollToItem(0) }
    LazyVerticalGrid(
        state = grid,
        columns = GridCells.Adaptive(minSize = if (wide) 200.dp else 152.dp),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
    ) {
        item(key = "search", span = { GridItemSpan(maxLineSpan) }) {
            SearchBar(
                onSubmit = { input -> AppSettings.resolveInput(input)?.let(callbacks.onOpenUrl) },
                onOpenBrowser = { callbacks.onOpenUrl(null) }
            )
        }
        if (state.recent.isNotEmpty() || state.queue.isNotEmpty()) {
            item(key = "continueHeader", span = { GridItemSpan(maxLineSpan) }) {
                ContinueWatchingHeader(
                    hasRecent = state.recent.isNotEmpty(),
                    queueCount = state.queue.size,
                    isCasting = state.isCasting,
                    busy = state.recastChecking,
                    onOpenQueue = callbacks.onOpenQueue,
                    onPlayQueue = callbacks.onPlayQueue
                )
            }
        }
        if (state.recent.isNotEmpty()) {
            item(key = "recent", span = { GridItemSpan(maxLineSpan) }) {
                RecentCastsRow(
                    entries = state.recent,
                    onRecast = callbacks.onRecast,
                    onRecastFromStart = callbacks.onRecastFromStart,
                    onQueue = callbacks.onQueueRecent,
                    onOpenPage = { entry -> entry.pageUrl?.let(callbacks.onOpenUrl) },
                    onRemove = CastHistory::remove,
                    horizontalPadding = 0.dp,
                    showTitle = false
                )
            }
        }
        item(key = "sitesTitle", span = { GridItemSpan(maxLineSpan) }) {
            Text(
                text = "Mis sitios",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        item(key = "chips", span = { GridItemSpan(maxLineSpan) }) {
            CategoryChipsRow(
                selectedCategory = state.selectedCategory,
                onCategorySelected = callbacks.onSelectCategory,
                horizontalPadding = 0.dp
            )
        }
        items(state.favorites, key = { site -> site.id }) { site ->
            SiteCard(
                site = site,
                onClick = { callbacks.onOpenUrl(site.url) },
                onEdit = { callbacks.onEditSite(site) },
                onDelete = { callbacks.onDeleteSite(site) }
            )
        }
        item(key = "add") {
            AddSiteCard(onClick = callbacks.onAddSite)
        }
    }
}

@Composable
private fun HomeFavoriteDialogs(
    dialogState: HomeFavoriteDialogState,
    viewModel: HomeViewModel
) {
    dialogState.siteToDelete?.let { site ->
        AlertDialog(
            onDismissRequest = { dialogState.siteToDelete = null },
            title = { Text("Eliminar sitio") },
            text = { Text("¿Querés sacar \"${site.title}\" de tus sitios?") },
            confirmButton = {
                Button(onClick = {
                    viewModel.deleteFavorite(site.id)
                    dialogState.siteToDelete = null
                }) { Text("Eliminar") }
            },
            dismissButton = {
                TextButton(
                    onClick = { dialogState.siteToDelete = null },
                    colors = ButtonDefaults.textButtonColors(contentColor = Castly.colors.accentText)
                ) { Text("Cancelar") }
            }
        )
    }
    if (dialogState.showAddDialog) {
        SiteDialog(
            onConfirm = { title, url, category ->
                viewModel.addFavorite(title, url, category)
                dialogState.showAddDialog = false
            },
            onDismiss = { dialogState.showAddDialog = false }
        )
    }
    dialogState.siteToEdit?.let { editing ->
        SiteDialog(
            initial = editing,
            onConfirm = { title, url, category ->
                viewModel.updateFavorite(editing, title, url, category)
                dialogState.siteToEdit = null
            },
            onDismiss = { dialogState.siteToEdit = null }
        )
    }
}

@Composable
private fun HomeCastSheets(
    castState: HomeCastState,
    isCasting: Boolean,
    queue: List<VideoUrl>,
    onShowSnackbar: (String) -> Unit
) {
    castState.recastPending?.let { entry ->
        CastDeviceSheet(
            videoUrl = entry.toVideoUrl(),
            pageTitle = entry.title,
            onDeviceSelected = { deviceId, choice ->
                CastManager.getDevice(deviceId)?.let { CastManager.startRecast(it, entry, castState.recastFromStart, choice) }
                castState.recastPending = null
            },
            onDismiss = { castState.recastPending = null }
        )
    }
    castState.queueStartPending?.let { head ->
        CastDeviceSheet(
            videoUrl = head,
            pageTitle = head.title,
            onDeviceSelected = { deviceId, choice ->
                CastManager.getDevice(deviceId)?.let { device ->
                    val popped = CastQueue.take(head) ?: head
                    CastManager.startQueued(device, popped, choice)
                }
                castState.queueStartPending = null
            },
            onDismiss = { castState.queueStartPending = null }
        )
    }
    castState.directVideoPending?.let { pendingVideo ->
        CastDeviceSheet(
            videoUrl = pendingVideo,
            pageTitle = pendingVideo.title,
            onDeviceSelected = { deviceId, choice ->
                CastManager.getDevice(deviceId)?.let { device ->
                    CastManager.startCast(device, pendingVideo, choice)
                }
                castState.directVideoPending = null
            },
            onDismiss = { castState.directVideoPending = null }
        )
    }
    if (castState.showIptvSheet) {
        IptvSheet(
            onCastChannel = { channelVideo ->
                castState.showIptvSheet = false
                castState.castDirectVideo(channelVideo)
            },
            onQueueChannel = castState::queueMessage,
            onDismiss = { castState.showIptvSheet = false }
        )
    }
    if (castState.showScreenMirrorSheet) {
        ScreenMirrorSheet(
            onStarted = { deviceName -> onShowSnackbar("Transmitiendo pantalla en $deviceName") },
            onDismiss = { castState.showScreenMirrorSheet = false }
        )
    }
    if (castState.showWebReceiverSheet) {
        WebReceiverSheet(onDismiss = { castState.showWebReceiverSheet = false })
    }
    if (castState.showQueueSheet) {
        CastQueueSheet(
            isCasting = isCasting,
            onPlayItem = { video ->
                if (isCasting) CastManager.playFromQueue(video) else castState.startSavedQueue(queue, video)
            },
            onPlayNext = {
                if (isCasting) CastManager.playNext() else castState.startSavedQueue(queue)
            },
            onDismiss = { castState.showQueueSheet = false }
        )
    }
}

internal fun formatMultiLocalQueueMessage(
    batch: CastQueue.BatchAddResult,
    unreadableCount: Int = 0
): String {
    if (batch.added > 0) {
        val base = if (batch.added == 1) {
            "1 video agregado a la cola (${batch.queueSize} en espera)"
        } else {
            "${batch.added} videos agregados a la cola (${batch.queueSize} en espera)"
        }
        return when {
            batch.skippedFull > 0 -> "$base · cola llena (máximo ${CastQueue.MAX_ITEMS})"
            unreadableCount == 1 -> "$base · 1 archivo no se pudo abrir"
            unreadableCount > 1 -> "$base · $unreadableCount archivos no se pudieron abrir"
            else -> base
        }
    }
    return when {
        batch.skippedFull > 0 -> "La cola está llena (máximo ${CastQueue.MAX_ITEMS} videos)"
        batch.duplicates > 0 -> "Esos videos ya estaban en la cola"
        else -> "No se pudieron abrir los archivos de video seleccionados"
    }
}
