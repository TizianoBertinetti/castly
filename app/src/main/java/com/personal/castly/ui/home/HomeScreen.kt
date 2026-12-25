package com.personal.castly.ui.home

import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.filled.ScreenShare
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.personal.castly.cast.CastManager
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.LocalMediaReader
import com.personal.castly.data.db.FavoriteCategory
import com.personal.castly.data.db.FavoriteEntity
import com.personal.castly.data.favicons.FaviconStore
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
import com.personal.castly.ui.theme.tabular
import com.personal.castly.ui.tour.LocalTour
import com.personal.castly.ui.tour.TourStep
import com.personal.castly.ui.tour.TourTarget
import com.personal.castly.ui.tour.tourTarget
import kotlin.math.abs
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
    var showAddDialog by remember { mutableStateOf(false) }
    var siteToEdit by remember { mutableStateOf<FavoriteEntity?>(null) }
    var siteToDelete by remember { mutableStateOf<FavoriteEntity?>(null) }
    val recent by CastHistory.entries.collectAsStateWithLifecycle()
    val queue by CastQueue.items.collectAsStateWithLifecycle()
    val castSession by CastManager.sessionState.collectAsStateWithLifecycle()
    val webReceiverState by CastManager.webReceiverState.collectAsStateWithLifecycle()
    var recastPending by remember { mutableStateOf<CastHistoryEntry?>(null) }
    var recastFromStart by remember { mutableStateOf(false) }
    var queueStartPending by remember { mutableStateOf<VideoUrl?>(null) }
    var directVideoPending by remember { mutableStateOf<VideoUrl?>(null) }
    var showIptvSheet by remember { mutableStateOf(false) }
    var showScreenMirrorSheet by remember { mutableStateOf(false) }
    var showWebReceiverSheet by remember { mutableStateOf(false) }
    var showQueueSheet by remember { mutableStateOf(false) }
    var recastChecking by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    fun castDirectVideo(video: VideoUrl) {
        if (recastChecking || recastPending != null || queueStartPending != null || directVideoPending != null) return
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

    val pickLocalVideo = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val (validVideos, unreadable) = withContext(Dispatchers.IO) {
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
                opened to failed
            }
            when {
                validVideos.isEmpty() -> {
                    onShowSnackbar(
                        if (uris.size == 1) "No se pudo abrir ese archivo de video"
                        else "No se pudieron abrir los archivos de video seleccionados"
                    )
                }
                uris.size == 1 -> {
                    castDirectVideo(validVideos.first())
                }
                else -> {
                    val batch = CastQueue.addAll(validVideos)
                    onShowSnackbar(formatMultiLocalQueueMessage(batch, unreadable))
                    if (batch.added > 0 && !castSession.isCasting) {
                        showQueueSheet = true
                    }
                }
            }
        }
    }

    // Volver a mandar: directo a la última TV si está prendida; si no, elegir
    fun recast(entry: CastHistoryEntry, fromStart: Boolean = false) {
        if (recastChecking || recastPending != null || queueStartPending != null || directVideoPending != null) return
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

    fun startSavedQueue(item: VideoUrl? = null) {
        val head = item ?: queue.firstOrNull() ?: return
        if (recastChecking || recastPending != null || queueStartPending != null || directVideoPending != null) return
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
            onOpenWebReceiver = { showWebReceiverSheet = true },
            onPickLocalVideo = { pickLocalVideo.launch(arrayOf("video/*")) },
            onOpenIptv = { showIptvSheet = true },
            onOpenScreenMirror = { showScreenMirrorSheet = true },
            labeled = roomForLabels
        )
        if (recastChecking) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().height(2.dp),
                color = MaterialTheme.colorScheme.primary
            )
        }

        val hasQueue = queue.isNotEmpty()
        when (hasAnyFavorite) {
            null -> {
                SearchBar(
                    onSubmit = { input -> AppSettings.resolveInput(input)?.let(onOpenUrl) },
                    onOpenBrowser = { onOpenUrl(null) },
                    modifier = Modifier
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                )
            }
            false -> {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                ) {
                    SearchBar(
                        onSubmit = { input -> AppSettings.resolveInput(input)?.let(onOpenUrl) },
                        onOpenBrowser = { onOpenUrl(null) },
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                    )
                    if (recent.isNotEmpty() || hasQueue) {
                        ContinueWatchingHeader(
                            hasRecent = recent.isNotEmpty(),
                            queueCount = queue.size,
                            isCasting = castSession.isCasting,
                            busy = recastChecking,
                            onOpenQueue = { showQueueSheet = true },
                            onPlayQueue = { startSavedQueue() },
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                        )
                    }
                    if (recent.isNotEmpty()) {
                        RecentCastsRow(
                            entries = recent,
                            onRecast = { recast(it) },
                            onRecastFromStart = { recast(it, fromStart = true) },
                            onQueue = ::queueRecent,
                            onOpenPage = { entry -> entry.pageUrl?.let(onOpenUrl) },
                            onRemove = CastHistory::remove,
                            showTitle = false
                        )
                    }
                    EmptyFavorites(
                        onOpenSearch = { onOpenUrl(null) },
                        onAdd = { showAddDialog = true },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
            true -> {
                val grid = rememberLazyGridState()
                val tourStep = LocalTour.current.step
                LaunchedEffect(tourStep) { if (tourStep == TourStep.SEARCH) grid.scrollToItem(0) }
                LazyVerticalGrid(
                    state = grid,
                    columns = GridCells.Adaptive(minSize = if (wide) 200.dp else 152.dp),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                ) {
                    item(key = "search", span = { GridItemSpan(maxLineSpan) }) {
                        SearchBar(
                            onSubmit = { input -> AppSettings.resolveInput(input)?.let(onOpenUrl) },
                            onOpenBrowser = { onOpenUrl(null) }
                        )
                    }
                    if (recent.isNotEmpty() || hasQueue) {
                        item(key = "continueHeader", span = { GridItemSpan(maxLineSpan) }) {
                            ContinueWatchingHeader(
                                hasRecent = recent.isNotEmpty(),
                                queueCount = queue.size,
                                isCasting = castSession.isCasting,
                                busy = recastChecking,
                                onOpenQueue = { showQueueSheet = true },
                                onPlayQueue = { startSavedQueue() }
                            )
                        }
                    }
                    if (recent.isNotEmpty()) {
                        item(key = "recent", span = { GridItemSpan(maxLineSpan) }) {
                            RecentCastsRow(
                                entries = recent,
                                onRecast = { recast(it) },
                                onRecastFromStart = { recast(it, fromStart = true) },
                                onQueue = ::queueRecent,
                                onOpenPage = { entry -> entry.pageUrl?.let(onOpenUrl) },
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
                            selectedCategory = selectedCategory,
                            onCategorySelected = viewModel::selectCategory,
                            horizontalPadding = 0.dp
                        )
                    }
                    items(favorites, key = { site -> site.id }) { site ->
                        SiteCard(
                            site = site,
                            onClick = { onOpenUrl(site.url) },
                            onEdit = { siteToEdit = site },
                            onDelete = { siteToDelete = site }
                        )
                    }
                    item(key = "add") {
                        AddSiteCard(onClick = { showAddDialog = true })
                    }
                }
            }
        }
    }

    siteToDelete?.let { site ->
        AlertDialog(
            onDismissRequest = { siteToDelete = null },
            title = { Text("Eliminar sitio") },
            text = { Text("¿Querés sacar \"${site.title}\" de tus sitios?") },
            confirmButton = {
                Button(onClick = {
                    viewModel.deleteFavorite(site.id)
                    siteToDelete = null
                }) { Text("Eliminar") }
            },
            dismissButton = {
                TextButton(
                    onClick = { siteToDelete = null },
                    colors = ButtonDefaults.textButtonColors(contentColor = Castly.colors.accentText)
                ) { Text("Cancelar") }
            }
        )
    }

    recastPending?.let { entry ->
        CastDeviceSheet(
            videoUrl = entry.toVideoUrl(),
            pageTitle = entry.title,
            onDeviceSelected = { deviceId, choice ->
                CastManager.getDevice(deviceId)?.let { CastManager.startRecast(it, entry, recastFromStart, choice) }
                recastPending = null
            },
            onDismiss = { recastPending = null }
        )
    }

    queueStartPending?.let { head ->
        CastDeviceSheet(
            videoUrl = head,
            pageTitle = head.title,
            onDeviceSelected = { deviceId, choice ->
                CastManager.getDevice(deviceId)?.let { device ->
                    val popped = CastQueue.take(head) ?: head
                    CastManager.startQueued(device, popped, choice)
                }
                queueStartPending = null
            },
            onDismiss = { queueStartPending = null }
        )
    }

    directVideoPending?.let { pendingVideo ->
        CastDeviceSheet(
            videoUrl = pendingVideo,
            pageTitle = pendingVideo.title,
            onDeviceSelected = { deviceId, choice ->
                CastManager.getDevice(deviceId)?.let { device ->
                    CastManager.startCast(device, pendingVideo, choice)
                }
                directVideoPending = null
            },
            onDismiss = { directVideoPending = null }
        )
    }

    if (showIptvSheet) {
        IptvSheet(
            onCastChannel = { channelVideo ->
                showIptvSheet = false
                castDirectVideo(channelVideo)
            },
            onQueueChannel = ::queueMessage,
            onDismiss = { showIptvSheet = false }
        )
    }

    if (showScreenMirrorSheet) {
        ScreenMirrorSheet(
            onStarted = { deviceName -> onShowSnackbar("Transmitiendo pantalla en $deviceName") },
            onDismiss = { showScreenMirrorSheet = false }
        )
    }

    if (showWebReceiverSheet) {
        WebReceiverSheet(
            onDismiss = { showWebReceiverSheet = false }
        )
    }

    if (showQueueSheet) {
        CastQueueSheet(
            isCasting = castSession.isCasting,
            onPlayItem = { video ->
                if (castSession.isCasting) CastManager.playFromQueue(video) else startSavedQueue(video)
            },
            onPlayNext = {
                if (castSession.isCasting) CastManager.playNext() else startSavedQueue()
            },
            onDismiss = { showQueueSheet = false }
        )
    }

    if (showAddDialog) {
        SiteDialog(
            onConfirm = { title, url, category ->
                viewModel.addFavorite(title, url, category)
                showAddDialog = false
            },
            onDismiss = { showAddDialog = false }
        )
    }

    siteToEdit?.let { editing ->
        SiteDialog(
            initial = editing,
            onConfirm = { title, url, category ->
                viewModel.updateFavorite(editing, title, url, category)
                siteToEdit = null
            },
            onDismiss = { siteToEdit = null }
        )
    }
}

@Composable
private fun ContinueWatchingHeader(
    hasRecent: Boolean,
    queueCount: Int,
    isCasting: Boolean,
    busy: Boolean,
    onOpenQueue: () -> Unit,
    onPlayQueue: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = if (hasRecent) "Seguir viendo" else "Cola de reproducción",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
        if (queueCount > 0) {
            Surface(
                onClick = onOpenQueue,
                shape = CircleShape,
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(Icons.AutoMirrored.Filled.QueueMusic, contentDescription = null, modifier = Modifier.size(14.dp))
                    Text(
                        text = "Cola ($queueCount)",
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
            if (!isCasting) {
                Surface(
                    onClick = { if (!busy) onPlayQueue() },
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(14.dp))
                        Text(
                            text = "Reproducir",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeHeader(
    isWebReceiverConnected: Boolean,
    onOpenWebReceiver: () -> Unit,
    onPickLocalVideo: () -> Unit,
    onOpenIptv: () -> Unit,
    onOpenScreenMirror: () -> Unit,
    labeled: Boolean
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.primary),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Cast,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(18.dp)
                )
            }
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Castly",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                SplashText()
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.tourTarget(TourTarget.SOURCES)
            ) {
                SourceButton(Icons.Filled.QrCode2, "TV con QR", "Receptor web por QR", labeled, isWebReceiverConnected, onOpenWebReceiver)
                SourceButton(Icons.AutoMirrored.Filled.ScreenShare, "Mi pantalla", "Transmitir pantalla", labeled, false, onOpenScreenMirror)
                SourceButton(Icons.Default.FolderOpen, "Mis videos", "Videos del celular", labeled, false, onPickLocalVideo)
                SourceButton(Icons.Default.LiveTv, "Canales", "Listas IPTV", labeled, false, onOpenIptv)
            }
        }
        // Con el contenido centrado, una línea que no llega a los bordes parece cortada
        if (!labeled) HorizontalDivider(thickness = 1.dp, color = Castly.colors.divider)
    }
}

/** De dónde sale el video. Con lugar lleva el nombre escrito; en un celular parado, solo el ícono. */
@Composable
private fun SourceButton(
    icon: ImageVector,
    label: String,
    description: String,
    labeled: Boolean,
    active: Boolean,
    onClick: () -> Unit
) {
    val tint = if (active) MaterialTheme.colorScheme.onPrimaryContainer else Castly.colors.accentText
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, if (active) MaterialTheme.colorScheme.primary else Castly.colors.divider),
        modifier = if (labeled) Modifier.height(40.dp) else Modifier.size(40.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = if (labeled) 14.dp else 0.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, contentDescription = description, tint = tint, modifier = Modifier.size(19.dp))
            if (labeled) Text(label, style = MaterialTheme.typography.labelLarge, color = tint, maxLines = 1)
        }
    }
}

@Composable
private fun SearchBar(
    onSubmit: (String) -> Unit,
    onOpenBrowser: () -> Unit,
    modifier: Modifier = Modifier
) {
    var text by remember { mutableStateOf("") }
    val focusManager = LocalFocusManager.current

    fun submitCurrent() {
        focusManager.clearFocus()
        onSubmit(text)
        text = ""
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .tourTarget(TourTarget.SEARCH)
            .clip(CircleShape)
            .background(Castly.colors.field)
            .border(1.dp, Castly.colors.divider, CircleShape)
            .padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Default.Search, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Spacer(modifier = Modifier.width(10.dp))
        Box(modifier = Modifier.weight(1f).padding(vertical = 14.dp)) {
            if (text.isEmpty()) {
                Text("Buscá o pegá un enlace…", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
            BasicTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go, keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(onGo = { submitCurrent() }),
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Buscar o pegar un enlace" }
            )
        }
        if (text.isNotBlank()) {
            IconButton(onClick = { text = "" }) {
                Icon(Icons.Default.Close, contentDescription = "Borrar búsqueda", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = { submitCurrent() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = "Ir", tint = Castly.colors.accentText)
            }
        } else {
            IconButton(onClick = onOpenBrowser) {
                Icon(Icons.Default.Language, contentDescription = "Abrir el navegador", tint = MaterialTheme.colorScheme.onSurface)
            }
        }
    }
}

@Composable
private fun CategoryChipsRow(
    selectedCategory: FavoriteCategory?,
    onCategorySelected: (FavoriteCategory?) -> Unit,
    horizontalPadding: Dp = 16.dp
) {
    val options = listOf<FavoriteCategory?>(null) + FavoriteCategory.entries
    LazyRow(
        contentPadding = PaddingValues(horizontal = horizontalPadding),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(options, key = { it?.name ?: "all" }) { category ->
            FilterChip(
                selected = selectedCategory == category,
                onClick = { onCategorySelected(category) },
                label = { Text(category?.displayName ?: "Todos") },
                shape = CircleShape,
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                ),
                border = FilterChipDefaults.filterChipBorder(
                    enabled = true,
                    selected = selectedCategory == category,
                    borderColor = MaterialTheme.colorScheme.outline
                )
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SiteCard(
    site: FavoriteEntity,
    onClick: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    var menu by remember { mutableStateOf(false) }
    val shortHost = remember(site.url) {
        AppSettings.normalizeSiteHost(site.url) ?: site.url.removePrefix("https://").removePrefix("http://")
    }

    Box {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, Castly.colors.divider),
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 62.dp)
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = { menu = true },
                    onLongClickLabel = "Opciones de ${site.title}"
                )
        ) {
            Row(
                modifier = Modifier.padding(start = 10.dp, end = 2.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SiteFaviconBadge(url = site.url, title = site.title)
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = site.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = shortHost,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(
                    onClick = { menu = true },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = "Opciones de ${site.title}",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(
                text = { Text("Editar") },
                onClick = { menu = false; onEdit() }
            )
            DropdownMenuItem(
                text = { Text("Eliminar") },
                onClick = { menu = false; onDelete() }
            )
        }
    }
}

private val FALLBACK_AVATAR_COLORS = listOf(
    Color(0xFF1E64E8),
    Color(0xFF15803D),
    Color(0xFF4338CA),
    Color(0xFF0891B2),
    Color(0xFFB45309),
    Color(0xFF6D28D9)
)

@Composable
private fun SiteFaviconBadge(url: String, title: String) {
    val faviconVersion by FaviconStore.version.collectAsStateWithLifecycle()
    val cachedBitmap = remember(url, faviconVersion) { FaviconStore.getCached(url) }
    LaunchedEffect(url) {
        if (FaviconStore.getCached(url) == null) {
            FaviconStore.fetchIfMissing(url)
        }
    }

    if (cachedBitmap != null) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(Color.White)
                .border(BorderStroke(0.5.dp, Castly.colors.divider), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Image(
                bitmap = cachedBitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
            )
        }
    } else {
        val keyHash = (AppSettings.normalizeSiteHost(url) ?: url).hashCode()
        val bg = FALLBACK_AVATAR_COLORS[abs(keyHash) % FALLBACK_AVATAR_COLORS.size]
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(bg),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = title.trim().take(1).uppercase().ifEmpty { "?" },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = Color.White
            )
        }
    }
}

@Composable
private fun AddSiteCard(onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = Color.Transparent,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 62.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.Add, contentDescription = null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(18.dp))
            }
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = "Agregar sitio",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun EmptyFavorites(
    onOpenSearch: () -> Unit,
    onAdd: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            "Todavía no guardaste sitios",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            "Navegá a cualquier página con video y tocalo para mandarlo al TV.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(24.dp))
        Button(onClick = onOpenSearch) {
            Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text("Abrir el buscador", fontWeight = FontWeight.SemiBold)
        }
        TextButton(onClick = onAdd) { Text("Agregar a mano", color = MaterialTheme.colorScheme.onSurface) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SiteDialog(
    initial: FavoriteEntity? = null,
    onConfirm: (title: String, url: String, category: FavoriteCategory) -> Unit,
    onDismiss: () -> Unit
) {
    var title by remember(initial) { mutableStateOf(initial?.title.orEmpty()) }
    var url by remember(initial) { mutableStateOf(initial?.url.orEmpty()) }
    var category by remember(initial) { mutableStateOf(initial?.category ?: FavoriteCategory.PELICULAS) }
    var showCategoryMenu by remember { mutableStateOf(false) }

    val domainPart = url.trim().removePrefix("https://").removePrefix("http://")
    val validUrl = domainPart.contains('.') && !domainPart.contains(' ')

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "Agregar sitio" else "Editar sitio") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Nombre") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("Dirección") },
                    placeholder = { Text("pagina.com") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth()
                )
                ExposedDropdownMenuBox(
                    expanded = showCategoryMenu,
                    onExpandedChange = { showCategoryMenu = it }
                ) {
                    OutlinedTextField(
                        value = category.displayName,
                        onValueChange = {},
                        label = { Text("Categoría") },
                        readOnly = true,
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = showCategoryMenu) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                    )
                    ExposedDropdownMenu(
                        expanded = showCategoryMenu,
                        onDismissRequest = { showCategoryMenu = false }
                    ) {
                        FavoriteCategory.entries.forEach { cat ->
                            DropdownMenuItem(
                                text = { Text(cat.displayName) },
                                onClick = {
                                    category = cat
                                    showCategoryMenu = false
                                }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(title, url, category) },
                enabled = title.isNotBlank() && validUrl
            ) { Text(if (initial == null) "Agregar" else "Guardar") }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                colors = ButtonDefaults.textButtonColors(contentColor = Castly.colors.accentText)
            ) { Text("Cancelar") }
        }
    )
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
