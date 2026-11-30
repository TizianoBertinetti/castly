package com.personal.castly.ui.cast

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.personal.castly.cast.CastManager
import com.personal.castly.cast.DiscoveredDevice
import com.personal.castly.cast.LanNetwork
import com.personal.castly.core.stream.StreamChoice
import com.personal.castly.core.stream.StreamOptions
import com.personal.castly.data.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.ui.theme.BrandTitle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CastDeviceSheet(
    videoUrl: VideoUrl?,
    pageTitle: String?,
    onDeviceSelected: (deviceId: String, choice: StreamChoice) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var devices by remember { mutableStateOf<List<DiscoveredDevice>>(emptyList()) }
    var isSearching by remember { mutableStateOf(true) }
    var searchRound by remember { mutableIntStateOf(0) }
    // Calidad, audio y subtítulos: arranca con lo guardado y se ofrece lo que tenga el video
    var options by remember { mutableStateOf(StreamOptions()) }
    var choice by remember { mutableStateOf(CastManager.savedChoiceForLastTv()) }
    // Si no se tocó la calidad acá, cada TV usa la que tiene guardada, no la de la última (UI-Dev)
    var choiceTouched by remember { mutableStateOf(false) }
    val subtitlesDefault = remember { AppSettings.subtitlesEnabled.value }
    LaunchedEffect(videoUrl) {
        if (videoUrl != null) options = withContext(Dispatchers.IO) { CastManager.probeOptions(videoUrl) }
    }
    val lastLocation = remember { AppSettings.knownTvLocations().firstOrNull() }
    // La última usada primero: es la que casi siempre se elige
    val sortedDevices = remember(devices) { devices.sortedByDescending { it.locationUrl == lastLocation } }

    LaunchedEffect(searchRound) {
        isSearching = true
        // Los TVs aparecen a medida que contestan; una búsqueda nueva no borra los que ya estaban
        CastManager.startDiscovery { found, searching ->
            if (found.isNotEmpty() || !searching) devices = found
            isSearching = searching
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(modifier = Modifier.padding(horizontal = 24.dp)) {
            Text("ENVIAR AL TV", style = BrandTitle, color = MaterialTheme.colorScheme.onSurface)
            Box(modifier = Modifier.padding(top = 2.dp, bottom = 20.dp).width(32.dp).height(2.dp).background(MaterialTheme.colorScheme.primary))

            if (videoUrl != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(16.dp))
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Movie, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(26.dp))
                    Spacer(modifier = Modifier.width(14.dp))
                    Column {
                        val title = pageTitle?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("http") }
                        Text(
                            text = title ?: "Video encontrado",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = videoSubtitle(videoUrl, pageTitle),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (!options.isEmpty) {
                    Spacer(modifier = Modifier.height(12.dp))
                    StreamChoicePicker(options, choice, subtitlesDefault, onChange = { choice = it; choiceTouched = true })
                }
                Spacer(modifier = Modifier.height(20.dp))
            }

            when {
                isSearching && devices.isEmpty() -> Column(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary, strokeWidth = 3.dp, modifier = Modifier.size(40.dp))
                    Spacer(modifier = Modifier.height(12.dp))
                    Text("Buscando televisores en tu Wi-Fi…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                devices.isEmpty() -> Column(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    val advice = remember(searchRound) {
                        NoTvHelp.advise(LanNetwork.status(), AppSettings.knownTvLocations().mapNotNull { runCatching { java.net.URL(it).host }.getOrNull() })
                    }
                    Text(
                        advice.title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    advice.tips.forEach { tip ->
                        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            Text("•", color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(end = 8.dp))
                            Text(tip, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Spacer(modifier = Modifier.height(16.dp))
                    Button(onClick = { searchRound++ }) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Buscar de nuevo")
                    }
                }
                else -> {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(sortedDevices, key = { it.id }) { device ->
                            DeviceRow(device = device, lastUsed = device.locationUrl == lastLocation, onClick = { onDeviceSelected(device.id, if (choiceTouched) choice else CastManager.savedChoiceFor(device)) })
                        }
                    }
                    TextButton(
                        onClick = { searchRound++ },
                        enabled = !isSearching,
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                    ) {
                        Text(if (isSearching) "Buscando…" else "¿No está tu TV? Buscar de nuevo", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            Spacer(modifier = Modifier.height(32.dp))
        }
    }
}

@Composable
private fun DeviceRow(device: DiscoveredDevice, lastUsed: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        color = Color.Transparent,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(vertical = 12.dp, horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .background(MaterialTheme.colorScheme.primary, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Tv,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(26.dp)
                )
            }
            Spacer(modifier = Modifier.width(16.dp))
            Column {
                Text(
                    text = device.friendlyName,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                val model = listOf(device.manufacturer, device.modelName).filter { it.isNotBlank() }.joinToString(" ")
                if (lastUsed) {
                    Text("La última que usaste", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                }
                Text(
                    text = listOf(model.ifBlank { "Smart TV" }, device.address).filter { it.isNotBlank() }.joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

private fun videoSubtitle(videoUrl: VideoUrl, pageTitle: String?): String {
    val isLive = videoUrl.type == StreamType.WEBSOCKET ||
        (videoUrl.type == StreamType.HLS && (videoUrl.url.contains("live", ignoreCase = true) || (pageTitle ?: "").contains("vivo", ignoreCase = true)))
    val kind = if (isLive) "Video en vivo" else "Video"
    val domain = (videoUrl.pageUrl ?: videoUrl.url).let {
        runCatching { java.net.URI(it).host }.getOrNull()
    }?.removePrefix("www.")?.removePrefix("m.")
    return listOfNotNull(domain, kind).joinToString(" · ").ifEmpty { kind }
}
