package com.personal.castly.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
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
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import com.personal.castly.cast.CastManager
import com.personal.castly.cast.SsdpDiscovery
import com.personal.castly.data.history.CastHistory
import com.personal.castly.data.history.CastHistoryEntry
import com.personal.castly.data.history.CastQueue
import com.personal.castly.ui.cast.CastDeviceSheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.personal.castly.data.db.FavoriteCategory
import com.personal.castly.data.db.FavoriteEntity
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.ui.theme.BrandTitle
import com.personal.castly.ui.theme.Castly
import com.personal.castly.ui.theme.themedHeader

/**
 * Inicio: encabezado rojinegro, barra para buscar o pegar un link y los sitios guardados.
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
    var siteToDelete by remember { mutableStateOf<FavoriteEntity?>(null) }
    val recent by CastHistory.entries.collectAsStateWithLifecycle()
    var recastPending by remember { mutableStateOf<CastHistoryEntry?>(null) }
    var recastFromStart by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // Volver a mandar: directo a la última TV si está prendida; si no, elegir
    fun recast(entry: CastHistoryEntry, fromStart: Boolean = false) {
        scope.launch {
            val device = if (AppSettings.castToLastTv.value) withContext(Dispatchers.IO) { CastManager.lastTvIfReachable() } else null
            if (device == null) {
                recastPending = entry
                recastFromStart = fromStart
            } else {
                CastManager.startRecast(device, entry, fromStart)
                onShowSnackbar("Enviando a ${device.friendlyName}")
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        HomeHeader()

        SearchBar(
            onSubmit = { input -> AppSettings.resolveInput(input)?.let(onOpenUrl) },
            onOpenBrowser = { onOpenUrl(null) },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
        )

        if (recent.isNotEmpty()) {
            RecentCastsRow(
                entries = recent,
                onRecast = { recast(it) },
                onRecastFromStart = { recast(it, fromStart = true) },
                onQueue = { entry ->
                    val size = CastQueue.add(entry.toVideoUrl())
                    onShowSnackbar(if (size < 0) "Ya está en la cola" else "Agregado a la cola ($size en espera)")
                },
                onOpenPage = { entry -> entry.pageUrl?.let(onOpenUrl) },
                onRemove = CastHistory::remove
            )
        }

        when (hasAnyFavorite) {
            null -> Unit // todavía cargando la base
            false -> EmptyFavorites(
                onOpenSearch = { onOpenUrl(null) },
                onAdd = { showAddDialog = true },
                modifier = Modifier.weight(1f)
            )
            true -> {
                CategoryChipsRow(
                    selectedCategory = selectedCategory,
                    onCategorySelected = viewModel::selectCategory
                )
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 100.dp),
                    contentPadding = PaddingValues(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    itemsIndexed(favorites, key = { _, site -> site.id }) { index, site ->
                        SiteCard(
                            site = site,
                            redInitial = index % 2 == 0,
                            onClick = { onOpenUrl(site.url) },
                            onLongClick = { siteToDelete = site }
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
                TextButton(onClick = { siteToDelete = null }) { Text("Cancelar") }
            }
        )
    }

    recastPending?.let { entry ->
        CastDeviceSheet(
            videoUrl = entry.toVideoUrl(),
            pageTitle = entry.title,
            onDeviceSelected = { deviceId, choice ->
                SsdpDiscovery.getDevice(deviceId)?.let { CastManager.startRecast(it, entry, recastFromStart, choice) }
                recastPending = null
            },
            onDismiss = { recastPending = null }
        )
    }

    if (showAddDialog) {
        AddSiteDialog(
            onConfirm = { title, url, category ->
                viewModel.addFavorite(title, url, category)
                showAddDialog = false
            },
            onDismiss = { showAddDialog = false }
        )
    }
}

@Composable
private fun HomeHeader() {
    Column {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .themedHeader()
                .statusBarsPadding()
                .height(104.dp)
                .padding(horizontal = 18.dp, vertical = 14.dp)
        ) {
            Text("CASTLY", style = BrandTitle, color = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.align(Alignment.TopStart))
            SplashText(modifier = Modifier.align(Alignment.BottomEnd).padding(end = 6.dp, bottom = 4.dp))
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(2.dp)
                .background(if (Castly.colors.hasSplitHeader) MaterialTheme.colorScheme.primary else Castly.colors.primaryPressed)
        )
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

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .background(Castly.colors.field)
            .border(1.dp, Castly.colors.fieldBorder, CircleShape)
            .padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Default.Search, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Spacer(modifier = Modifier.width(10.dp))
        Box(modifier = Modifier.weight(1f).padding(vertical = 14.dp)) {
            if (text.isEmpty()) {
                Text("Buscá o pegá un link", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
            BasicTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go, keyboardType = KeyboardType.Uri),
                keyboardActions = KeyboardActions(onGo = {
                    focusManager.clearFocus()
                    onSubmit(text)
                    text = ""
                }),
                modifier = Modifier.fillMaxWidth()
            )
        }
        IconButton(onClick = onOpenBrowser) {
            Icon(Icons.Default.Language, contentDescription = "Abrir el navegador", tint = MaterialTheme.colorScheme.onSurface)
        }
    }
}

@Composable
private fun CategoryChipsRow(
    selectedCategory: FavoriteCategory?,
    onCategorySelected: (FavoriteCategory?) -> Unit
) {
    val options = listOf<FavoriteCategory?>(null) + FavoriteCategory.entries
    LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp),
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
    redInitial: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .aspectRatio(0.9f)
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick, onLongClickLabel = "Borrar sitio")
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .background(if (redInitial) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = site.title.trim().take(1).uppercase().ifEmpty { "?" },
                    style = BrandTitle.copy(fontSize = MaterialTheme.typography.titleLarge.fontSize),
                    color = if (redInitial) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.background
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = site.title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
        }
        IconButton(
            onClick = onLongClick,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .size(32.dp)
                .padding(4.dp)
        ) {
            Icon(
                Icons.Default.MoreVert,
                contentDescription = "Opciones de ${site.title}",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun AddSiteCard(onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .aspectRatio(0.9f)
            .clip(RoundedCornerShape(16.dp))
            .border(BorderStroke(1.dp, MaterialTheme.colorScheme.outline), RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Default.Add, contentDescription = null, tint = MaterialTheme.colorScheme.onSurface)
        }
        Spacer(modifier = Modifier.height(10.dp))
        Text("Agregar", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
        run {
            Button(onClick = onOpenSearch) {
                Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Abrir el buscador", fontWeight = FontWeight.SemiBold)
            }
        }
        TextButton(onClick = onAdd) { Text("Agregar a mano", color = MaterialTheme.colorScheme.onSurface) }
    }
}

@Composable
private fun AddSiteDialog(
    onConfirm: (title: String, url: String, category: FavoriteCategory) -> Unit,
    onDismiss: () -> Unit
) {
    var title by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var category by remember { mutableStateOf(FavoriteCategory.PELICULAS) }
    var showCategoryMenu by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Agregar sitio") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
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
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth()
                )
                Box {
                    OutlinedTextField(
                        value = category.displayName,
                        onValueChange = {},
                        label = { Text("Categoría") },
                        readOnly = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .clickable { showCategoryMenu = true }
                    )
                    DropdownMenu(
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
                enabled = title.isNotBlank() && url.removePrefix("https://").removePrefix("http://").contains('.')
            ) { Text("Agregar") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        }
    )
}
