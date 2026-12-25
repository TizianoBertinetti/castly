package com.personal.castly.ui.iptv

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.PlaylistAddCheck
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.IptvChannel
import com.personal.castly.core.stream.LocalMediaReader
import com.personal.castly.data.history.CastQueue
import com.personal.castly.data.iptv.IptvPlaylist
import com.personal.castly.data.iptv.IptvStore
import com.personal.castly.ui.theme.BrandTitle
import com.personal.castly.ui.theme.Castly
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val FILTER_ALL = "__all__"
private const val FILTER_FAVORITES = "__fav__"

/** Hoja para importar, explorar, filtrar y enviar canales de listas IPTV (`.m3u`). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IptvSheet(
    onCastChannel: (VideoUrl) -> Unit,
    onQueueChannel: (VideoUrl) -> String,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val playlists by IptvStore.playlists.collectAsStateWithLifecycle()
    val favoriteUrls by IptvStore.favoriteUrls.collectAsStateWithLifecycle()
    val loadingPlaylists by IptvStore.loading.collectAsStateWithLifecycle()
    val queue by CastQueue.items.collectAsStateWithLifecycle()
    val queuedUrls = remember(queue) { queue.map { it.url }.toSet() }

    LaunchedEffect(Unit) {
        IptvStore.ensureLoaded()
    }

    var selectedListId by remember { mutableStateOf(playlists.firstOrNull()?.id) }
    var searchQuery by remember { mutableStateOf("") }
    var selectedGroup by remember { mutableStateOf(FILTER_ALL) }
    var busy by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var showImportUrlDialog by remember { mutableStateOf(false) }
    var listToDelete by remember { mutableStateOf<IptvPlaylist?>(null) }

    LaunchedEffect(playlists) {
        if (playlists.none { it.id == selectedListId }) {
            selectedListId = playlists.firstOrNull()?.id
            selectedGroup = FILTER_ALL
        }
    }

    val activePlaylist = remember(playlists, selectedListId) {
        playlists.firstOrNull { it.id == selectedListId } ?: playlists.firstOrNull()
    }

    fun handleImportResult(result: IptvStore.ImportResult, actionLabel: String) {
        when (result) {
            is IptvStore.ImportResult.Success -> {
                selectedListId = result.playlist.id
                selectedGroup = FILTER_ALL
                searchQuery = ""
                val truncNote = if (result.truncated) " (límite de 5000 canales)" else ""
                statusMessage = "$actionLabel: ${result.playlist.channels.size} canales$truncNote" to false
            }
            is IptvStore.ImportResult.Error -> {
                statusMessage = result.message to true
            }
        }
    }

    val pickLocalM3u = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null || busy) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            statusMessage = null
            try {
                val (fileName, text) = withContext(Dispatchers.IO) {
                    val name = LocalMediaReader.displayName(context, uri.toString())
                        ?.substringBeforeLast('.')
                        ?.trim()
                        .orEmpty()
                    val body = LocalMediaReader.readTextBounded(
                        context,
                        uri.toString(),
                        IptvStore.MAX_M3U_BYTES,
                        "la lista .m3u"
                    )
                    name to body
                }
                if (text == null) {
                    statusMessage = "No se pudo leer el archivo (máximo 8 MB)" to true
                } else {
                    val res = withContext(Dispatchers.IO) {
                        IptvStore.importFromText(name = fileName.ifBlank { "Lista local" }, rawText = text)
                    }
                    handleImportResult(res, "Lista importada")
                }
            } finally {
                busy = false
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        val groups = remember(activePlaylist) {
            activePlaylist?.channels.orEmpty().mapNotNull { it.group?.trim()?.takeIf(String::isNotEmpty) }.distinct()
        }
        val favCount = remember(activePlaylist, favoriteUrls) {
            activePlaylist?.channels.orEmpty().count { it.url in favoriteUrls }
        }
        LaunchedEffect(activePlaylist?.id, groups) {
            if (selectedGroup != FILTER_ALL && selectedGroup != FILTER_FAVORITES && selectedGroup !in groups) {
                selectedGroup = FILTER_ALL
            }
        }

        val filtered = remember(activePlaylist, searchQuery, selectedGroup, favoriteUrls) {
            val q = searchQuery.trim()
            activePlaylist?.channels.orEmpty().filter { ch ->
                val matchesGroup = when (selectedGroup) {
                    FILTER_ALL -> true
                    FILTER_FAVORITES -> ch.url in favoriteUrls
                    else -> ch.group?.trim() == selectedGroup
                }
                val matchesQuery = q.isEmpty() ||
                    ch.name.contains(q, ignoreCase = true) ||
                    ch.group?.contains(q, ignoreCase = true) == true
                matchesGroup && matchesQuery
            }
        }

        // Una sola lista para toda la hoja: con el celular acostado, los controles no dejaban ver los canales
        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = 24.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            item(key = "controles") {
                Column {
                    Text("LISTAS IPTV", style = BrandTitle, color = MaterialTheme.colorScheme.onSurface)
                    Box(
                        modifier = Modifier
                            .padding(top = 2.dp, bottom = 10.dp)
                            .width(32.dp)
                            .height(2.dp)
                            .background(MaterialTheme.colorScheme.primary)
                    )
                    Text(
                        text = "Importá tu propia lista .m3u por enlace o archivo local para ver canales en el TV.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        OutlinedButton(
                            onClick = { showImportUrlDialog = true },
                            enabled = !busy,
                            shape = CircleShape,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Icon(Icons.Default.Link, contentDescription = null, modifier = Modifier.size(18.dp), tint = Castly.colors.accentText)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Importar URL", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = { pickLocalM3u.launch(arrayOf("*/*")) },
                            enabled = !busy,
                            shape = CircleShape,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp), tint = Castly.colors.accentText)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Archivo .m3u", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }

                    if (busy || loadingPlaylists) {
                        Spacer(modifier = Modifier.height(10.dp))
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth().height(2.dp),
                            color = MaterialTheme.colorScheme.primary
                        )
                    }

                    statusMessage?.let { (msg, isError) ->
                        Spacer(modifier = Modifier.height(8.dp))
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            )
                        }
                    }

                    if (activePlaylist == null) {
                        Spacer(modifier = Modifier.height(18.dp))
                        Text(
                            text = if (loadingPlaylists) {
                                "Cargando listas guardadas..."
                            } else {
                                "Todavía no importaste ninguna lista. Pegá la URL de un archivo .m3u o elegilo desde tu teléfono."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(32.dp))
                    } else {
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                items(playlists, key = { it.id }) { pl ->
                                    FilterChip(
                                        selected = pl.id == activePlaylist.id,
                                        onClick = {
                                            selectedListId = pl.id
                                            selectedGroup = FILTER_ALL
                                            searchQuery = ""
                                        },
                                        label = { Text("${pl.name} (${pl.channels.size})", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                        shape = CircleShape,
                                        colors = FilterChipDefaults.filterChipColors(
                                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                                        )
                                    )
                                }
                            }
                            if (activePlaylist.sourceUrl != null) {
                                IconButton(
                                    enabled = !busy,
                                    onClick = {
                                        scope.launch {
                                            busy = true
                                            statusMessage = null
                                            try {
                                                val res = withContext(Dispatchers.IO) {
                                                    IptvStore.refreshPlaylist(activePlaylist.id)
                                                }
                                                handleImportResult(res, "Lista actualizada")
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    }
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = "Actualizar lista ${activePlaylist.name}")
                                }
                            }
                            IconButton(
                                enabled = !busy,
                                onClick = { listToDelete = activePlaylist }
                            ) {
                                Icon(Icons.Default.Delete, contentDescription = "Eliminar lista ${activePlaylist.name}")
                            }
                        }

                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = { Text("Buscar canal…") },
                            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                            trailingIcon = if (searchQuery.isNotEmpty()) ({
                                IconButton(onClick = { searchQuery = "" }) {
                                    Icon(Icons.Default.Close, contentDescription = "Limpiar búsqueda")
                                }
                            }) else null,
                            singleLine = true,
                            shape = CircleShape,
                            modifier = Modifier.fillMaxWidth()
                        )

                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(top = 8.dp, bottom = 6.dp)
                        ) {
                            item(key = FILTER_ALL) {
                                GroupChip(
                                    label = "Todos",
                                    selected = selectedGroup == FILTER_ALL,
                                    onClick = { selectedGroup = FILTER_ALL }
                                )
                            }
                            item(key = FILTER_FAVORITES) {
                                GroupChip(
                                    label = "Favoritos ($favCount)",
                                    selected = selectedGroup == FILTER_FAVORITES,
                                    onClick = { selectedGroup = FILTER_FAVORITES }
                                )
                            }
                            items(groups, key = { it }) { group ->
                                GroupChip(
                                    label = group,
                                    selected = selectedGroup == group,
                                    onClick = { selectedGroup = group }
                                )
                            }
                        }

                        if (filtered.isEmpty()) {
                            Text(
                                text = "No hay canales que coincidan con ese filtro.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 24.dp)
                            )
                            Spacer(modifier = Modifier.height(16.dp))
                        }
                    }
                }
            }
            if (activePlaylist != null) {
                items(filtered, key = { it.url }) { channel ->
                    IptvChannelRow(
                        channel = channel,
                        isFavorite = channel.url in favoriteUrls,
                        inQueue = channel.url in queuedUrls,
                        onCast = { onCastChannel(channel.toVideoUrl()) },
                        onToggleFavorite = { IptvStore.toggleFavorite(channel.url) },
                        onAddToQueue = {
                            val feedback = onQueueChannel(channel.toVideoUrl())
                            statusMessage = feedback to false
                        }
                    )
                }
            }
        }
    }

    if (showImportUrlDialog) {
        ImportUrlDialog(
            onConfirm = { url, name ->
                showImportUrlDialog = false
                scope.launch {
                    busy = true
                    statusMessage = null
                    try {
                        val res = withContext(Dispatchers.IO) {
                            IptvStore.importFromUrl(url = url, customName = name)
                        }
                        handleImportResult(res, "Lista importada")
                    } finally {
                        busy = false
                    }
                }
            },
            onDismiss = { showImportUrlDialog = false }
        )
    }

    listToDelete?.let { playlist ->
        AlertDialog(
            onDismissRequest = { listToDelete = null },
            title = { Text("Eliminar lista IPTV") },
            text = { Text("¿Querés borrar \"${playlist.name}\" de tus listas guardadas?") },
            confirmButton = {
                Button(onClick = {
                    IptvStore.deletePlaylist(playlist.id)
                    statusMessage = null
                    listToDelete = null
                }) { Text("Eliminar") }
            },
            dismissButton = {
                TextButton(
                    onClick = { listToDelete = null },
                    colors = ButtonDefaults.textButtonColors(contentColor = Castly.colors.accentText)
                ) { Text("Cancelar") }
            }
        )
    }
}

@Composable
private fun GroupChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        shape = CircleShape,
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer
        )
    )
}

@Composable
private fun IptvChannelRow(
    channel: IptvChannel,
    isFavorite: Boolean,
    inQueue: Boolean,
    onCast: () -> Unit,
    onToggleFavorite: () -> Unit,
    onAddToQueue: () -> Unit
) {
    Surface(
        onClick = onCast,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, Castly.colors.divider),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = channel.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val subtitle = channel.group?.takeIf { it.isNotBlank() }
                    ?: channel.url.substringAfter("://").substringBefore('/')
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(onClick = onToggleFavorite) {
                Icon(
                    imageVector = if (isFavorite) Icons.Default.Star else Icons.Default.StarBorder,
                    contentDescription = if (isFavorite) "Quitar ${channel.name} de favoritos" else "Marcar ${channel.name} como favorito",
                    tint = if (isFavorite) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = onAddToQueue) {
                Icon(
                    imageVector = if (inQueue) Icons.AutoMirrored.Filled.PlaylistAddCheck else Icons.AutoMirrored.Filled.PlaylistAdd,
                    contentDescription = if (inQueue) "${channel.name} ya está en la cola" else "Agregar ${channel.name} a la cola",
                    tint = if (inQueue) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ImportUrlDialog(
    onConfirm: (url: String, name: String) -> Unit,
    onDismiss: () -> Unit
) {
    var url by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    val valid = url.trim().length > 4 && !url.trim().any { it.isWhitespace() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Importar lista .m3u") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("Enlace de la lista") },
                    placeholder = { Text("https://ejemplo.com/canales.m3u") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Nombre (opcional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(url, name) },
                enabled = valid
            ) { Text("Importar") }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                colors = ButtonDefaults.textButtonColors(contentColor = Castly.colors.accentText)
            ) { Text("Cancelar") }
        }
    )
}
