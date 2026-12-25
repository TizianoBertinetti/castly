package com.personal.castly.ui.cast

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ScreenShare
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.personal.castly.cast.CastManager
import com.personal.castly.cast.ChromecastController
import com.personal.castly.cast.DiscoveredDevice
import com.personal.castly.cast.LanNetwork
import com.personal.castly.cast.LastTv
import com.personal.castly.cast.ScreenMirrorConfig
import com.personal.castly.cast.WebReceiverController
import com.personal.castly.ui.theme.Castly
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI

/**
 * Hoja modal para transmitir la pantalla del teléfono en vivo al Smart TV por DLNA (`MediaProjection`),
 * elegir resolución/audio interno y ofrecer acceso rápido al Cast inalámbrico del sistema (Miracast).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScreenMirrorSheet(
    onStarted: (deviceName: String) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val discovery = rememberMirrorDiscovery()
    var showWebReceiverSheet by remember { mutableStateOf(false) }

    var maxHeight by remember { mutableIntStateOf(720) }
    var includeAudio by remember { mutableStateOf(false) }
    var audioNote by remember { mutableStateOf<String?>(null) }

    val webState by CastManager.webReceiverState.collectAsStateWithLifecycle()
    val connectedWebDevice = remember(webState.connected) { WebReceiverController.activeDevice() }
    val lastLocation = remember { LastTv.current()?.location }
    val sortedDevices = remember(discovery.devices) {
        discovery.devices
            .filterNot { ChromecastController.isChromecast(it) }
            .sortedByDescending { it.locationUrl == lastLocation }
    }
    val allTargets = remember(connectedWebDevice, sortedDevices) {
        listOfNotNull(connectedWebDevice) + sortedDevices
    }

    val launchMirrorConsent = rememberMirrorConsentLauncher(
        maxHeight = maxHeight,
        includeAudio = includeAudio,
        onStarted = onStarted,
        onDismiss = onDismiss
    )

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentWindowInsets = { WindowInsets(0) }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            MirrorSheetHeader(isSearching = discovery.isSearching, onSearch = { if (!discovery.isSearching) discovery.retry() })
            MirrorQualityCard(
                maxHeight = maxHeight,
                onMaxHeightChange = { maxHeight = it },
                includeAudio = includeAudio,
                audioNote = audioNote,
                onAudioStateChange = { enabled, note ->
                    includeAudio = enabled
                    audioNote = note
                }
            )
            MirrorInfoNotice()
            if (allTargets.isEmpty() && !discovery.isSearching) {
                MirrorEmptyTargetsCard(onRetry = discovery.retry)
            } else if (allTargets.isNotEmpty()) {
                MirrorTargetsSection(
                    targets = allTargets,
                    lastLocation = lastLocation,
                    onSelectDevice = launchMirrorConsent
                )
            }
            MirrorWebReceiverCard(
                hasConnectedWebDevice = connectedWebDevice != null,
                onClick = { showWebReceiverSheet = true }
            )
            MirrorSystemCastButton(onError = { audioNote = it })
        }
    }

    if (showWebReceiverSheet) {
        WebReceiverSheet(
            onDismiss = { showWebReceiverSheet = false },
            onConnected = { webDevice -> launchMirrorConsent(webDevice) }
        )
    }
}

private data class MirrorDiscoveryState(
    val devices: List<DiscoveredDevice>,
    val isSearching: Boolean,
    val retry: () -> Unit
)

@Composable
private fun rememberMirrorDiscovery(): MirrorDiscoveryState {
    var devices by remember { mutableStateOf<List<DiscoveredDevice>>(emptyList()) }
    var isSearching by remember { mutableStateOf(true) }
    var searchRound by remember { mutableIntStateOf(0) }

    LaunchedEffect(searchRound) {
        isSearching = true
        withContext(Dispatchers.IO) { CastManager.pruneWebReceiverIfExpired() }
        CastManager.startDiscovery { found, searching ->
            devices = found
            isSearching = searching
        }
    }

    return MirrorDiscoveryState(
        devices = devices,
        isSearching = isSearching,
        retry = { searchRound++ }
    )
}

@Composable
private fun rememberMirrorConsentLauncher(
    maxHeight: Int,
    includeAudio: Boolean,
    onStarted: (deviceName: String) -> Unit,
    onDismiss: () -> Unit
): (DiscoveredDevice) -> Unit {
    val context = LocalContext.current
    var pendingDevice by remember { mutableStateOf<DiscoveredDevice?>(null) }
    var pendingAfterNotification by remember { mutableStateOf<(() -> Unit)?>(null) }

    val projectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val device = pendingDevice
        pendingDevice = null
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null && device != null) {
            CastManager.startScreenMirror(
                device = device,
                resultCode = result.resultCode,
                data = data,
                config = ScreenMirrorConfig(maxHeight = maxHeight, includeAudio = includeAudio)
            )
            onStarted(device.friendlyName)
            onDismiss()
        }
    }

    val notificationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        pendingAfterNotification?.invoke()
        pendingAfterNotification = null
    }

    return { device ->
        val projectionManager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val startCapture = {
            pendingDevice = device
            projectionLauncher.launch(projectionManager.createScreenCaptureIntent())
        }
        val needsNotification = Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) != PackageManager.PERMISSION_GRANTED
        if (needsNotification) {
            pendingAfterNotification = startCapture
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startCapture()
        }
    }
}

@Composable
private fun MirrorSheetHeader(isSearching: Boolean, onSearch: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ScreenShare,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp)
            )
            Text(
                text = "Transmitir pantalla",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
        }

        OutlinedButton(
            onClick = onSearch,
            enabled = !isSearching,
            shape = CircleShape,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            modifier = Modifier.defaultMinSize(minHeight = 36.dp)
        ) {
            if (isSearching) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(6.dp))
                Text("Buscando", style = MaterialTheme.typography.labelLarge)
            } else {
                Icon(imageVector = Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Buscar", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun MirrorQualityCard(
    maxHeight: Int,
    onMaxHeightChange: (Int) -> Unit,
    includeAudio: Boolean,
    audioNote: String?,
    onAudioStateChange: (enabled: Boolean, note: String?) -> Unit
) {
    val recordAudioLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            onAudioStateChange(true, null)
        } else {
            onAudioStateChange(false, "Sin permiso de audio se transmitirá solo video.")
        }
    }

    // Configuración de resolución y audio interno
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, Castly.colors.divider)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Resolución de salida",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            val chipColors = FilterChipDefaults.filterChipColors(
                selectedContainerColor = MaterialTheme.colorScheme.primary,
                selectedLabelColor = MaterialTheme.colorScheme.onPrimary
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = maxHeight == 720,
                    onClick = { onMaxHeightChange(720) },
                    label = { Text("720p · fluida") },
                    colors = chipColors
                )
                FilterChip(
                    selected = maxHeight == 540,
                    onClick = { onMaxHeightChange(540) },
                    label = { Text("540p · menos batería") },
                    colors = chipColors
                )
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MirrorInternalAudioRow(
                    includeAudio = includeAudio,
                    audioNote = audioNote,
                    onAudioStateChange = onAudioStateChange,
                    onRequestAudioPermission = { recordAudioLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                )
            }
        }
    }
}

@Composable
private fun MirrorInternalAudioRow(
    includeAudio: Boolean,
    audioNote: String?,
    onAudioStateChange: (enabled: Boolean, note: String?) -> Unit,
    onRequestAudioPermission: () -> Unit
) {
    val context = LocalContext.current

    HorizontalDivider(color = Castly.colors.divider)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = "Incluir audio interno",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = "Sonido de apps y videos (pide permiso de audio)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = includeAudio,
            onCheckedChange = { enable ->
                if (!enable) {
                    onAudioStateChange(false, null)
                } else {
                    val hasPerm = ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                    if (hasPerm) {
                        onAudioStateChange(true, null)
                    } else {
                        onRequestAudioPermission()
                    }
                }
            }
        )
    }
    audioNote?.let { note ->
        Text(
            text = note,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
    }
}

@Composable
private fun MirrorInfoNotice() {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, Castly.colors.divider)
    ) {
        Text(
            text = "La pantalla se transmite como video en vivo (1 a 2 s en navegador, 2 a 6 s en DLNA). Las apps protegidas (bancos, Netflix, Disney+) se ven en negro por seguridad de Android.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(12.dp)
        )
    }
}

@Composable
private fun MirrorEmptyTargetsCard(onRetry: () -> Unit) {
    val lanMissing = LanNetwork.current() == null
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, Castly.colors.divider)
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.WifiOff,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(30.dp)
            )
            Text(
                text = if (lanMissing) "Conectate a la red Wi-Fi" else "No encontramos TVs DLNA en tu Wi-Fi",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = if (lanMissing) {
                    "Necesitás estar en la misma red Wi-Fi que el Smart TV o navegador."
                } else {
                    "Asegurate de que el TV esté encendido en el mismo Wi-Fi o usá el receptor web por QR abajo."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedButton(
                onClick = onRetry,
                shape = CircleShape,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
            ) {
                Icon(imageVector = Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Volver a buscar")
            }
        }
    }
}

@Composable
private fun MirrorTargetsSection(
    targets: List<DiscoveredDevice>,
    lastLocation: String?,
    onSelectDevice: (DiscoveredDevice) -> Unit
) {
    Text(
        text = "Elegí el destino",
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 4.dp)
    )
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, Castly.colors.divider)
    ) {
        Column {
            targets.forEachIndexed { index, device ->
                if (index > 0) HorizontalDivider(color = Castly.colors.divider)
                MirrorDeviceRow(
                    device = device,
                    isWeb = WebReceiverController.isWebReceiver(device),
                    isLastUsed = device.locationUrl == lastLocation,
                    onClick = { onSelectDevice(device) }
                )
            }
        }
    }
}

@Composable
private fun MirrorWebReceiverCard(hasConnectedWebDevice: Boolean, onClick: () -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(
                role = Role.Button,
                onClickLabel = "Transmitir a navegador con QR",
                onClick = onClick
            ),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, Castly.colors.divider)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.QrCode2,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp)
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = if (hasConnectedWebDevice) "Vincular otro navegador (QR)" else "Transmitir a navegador (QR / TV / PC)",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Mostrá la pantalla en cualquier Smart TV o PC sin instalar apps",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Icon(
                imageVector = Icons.Filled.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun MirrorSystemCastButton(onError: (String) -> Unit) {
    val context = LocalContext.current
    OutlinedButton(
        onClick = {
            val launched = runCatching {
                context.startActivity(Intent(Settings.ACTION_CAST_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess
            if (!launched) {
                onError("Este teléfono no ofrece menú nativo de Cast inalámbrico.")
            }
        },
        shape = CircleShape,
        modifier = Modifier.fillMaxWidth()
    ) {
        Icon(imageVector = Icons.Default.Cast, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text("Cast inalámbrico del sistema (Miracast)")
    }
}

@Composable
private fun MirrorDeviceRow(
    device: DiscoveredDevice,
    isWeb: Boolean,
    isLastUsed: Boolean,
    onClick: () -> Unit
) {
    val host = remember(device.address, device.locationUrl) {
        device.address.ifBlank { runCatching { URI(device.locationUrl).host.orEmpty() }.getOrDefault("") }
    }
    val subline = remember(device.manufacturer, device.modelName, host, isLastUsed, isWeb) {
        buildList {
            if (isWeb) add("Conectado")
            else if (isLastUsed) add("Último usado")
            listOfNotNull(
                device.manufacturer.takeIf { it.isNotBlank() && !isWeb },
                device.modelName.takeIf { it.isNotBlank() && !isWeb }
            ).joinToString(" ").takeIf { it.isNotBlank() }?.let(::add)
            if (isWeb) add("Navegador web")
            host.takeIf { it.isNotBlank() }?.let(::add)
        }.joinToString(" · ")
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier.size(38.dp),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (isWeb) Icons.Filled.Language else Icons.Filled.Tv,
                contentDescription = null,
                tint = if (isWeb || isLastUsed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp)
            )
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = device.friendlyName,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (subline.isNotEmpty()) {
                Text(
                    text = subline,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Icon(
            imageVector = Icons.Filled.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
    }
}
