package com.personal.castly.ui.browser

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.personal.castly.cast.CastManager
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.ui.cast.CastDeviceSheet
import com.personal.castly.ui.cast.RemoteControlSheet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class BrowserSheetFlags {
    var showCast by mutableStateOf(false)
    var showDetectedVideos by mutableStateOf(false)
    var showTabs by mutableStateOf(false)
    var showChangeTv by mutableStateOf(false)
    var showRemote by mutableStateOf(false)
    var showRequestLog by mutableStateOf(false)
}

internal data class BrowserOverlayData(
    val tabs: List<BrowserTabSummary>,
    val resolvedTabId: String,
    val activeHolder: TabWebViewHolder,
    val detectedVideo: VideoUrl?,
    val detectedVideos: List<VideoUrl>,
    val isCasting: Boolean,
    val remoteDocked: Boolean
)

@Composable
internal fun BrowserOverlays(
    sheets: BrowserSheetFlags,
    data: BrowserOverlayData,
    viewModel: BrowserViewModel,
    snackbarHostState: SnackbarHostState,
    actionScope: CoroutineScope,
    askNotificationsThen: (() -> Unit) -> Unit,
    onNavigateUp: () -> Unit
) {
    if (sheets.showTabs) {
        BrowserTabsSheet(
            tabs = data.tabs,
            onSelectTab = { id ->
                viewModel.selectTab(id)
                sheets.showTabs = false
            },
            onCloseTab = { id ->
                val closedLast = viewModel.closeTab(id)
                if (closedLast) {
                    sheets.showTabs = false
                    onNavigateUp()
                }
            },
            onNewTab = {
                viewModel.openNewTab(AppSettings.searchEngine.value.homeUrl)
                sheets.showTabs = false
            },
            onDismiss = { sheets.showTabs = false }
        )
    }

    BrowserCastOverlays(sheets = sheets, data = data, viewModel = viewModel)

    if (sheets.showDetectedVideos && data.detectedVideos.isNotEmpty()) {
        BrowserDetectedVideosModal(
            sheets = sheets,
            data = data,
            viewModel = viewModel,
            snackbarHostState = snackbarHostState,
            actionScope = actionScope,
            askNotificationsThen = askNotificationsThen
        )
    }

    if (sheets.showRequestLog) {
        RequestLogSheet(pageUrl = data.activeHolder.webView.url, onDismiss = { sheets.showRequestLog = false })
    }
}

@Composable
private fun BrowserCastOverlays(
    sheets: BrowserSheetFlags,
    data: BrowserOverlayData,
    viewModel: BrowserViewModel
) {
    if (sheets.showCast) {
        val enrichedVideo = viewModel.videoToCast(data.activeHolder.webView.title, data.detectedVideo)
        CastDeviceSheet(
            videoUrl = enrichedVideo,
            pageTitle = data.activeHolder.webView.title,
            onDeviceSelected = { deviceId, choice ->
                val started = viewModel.onCastDeviceSelected(deviceId, data.activeHolder.webView.title, choice)
                sheets.showCast = false
                sheets.showRemote = started != null
            },
            onDismiss = { sheets.showCast = false },
            detectedVideos = data.detectedVideos,
            onSelectVideo = { viewModel.selectDetectedVideo(it.url) }
        )
    }

    if (sheets.showChangeTv) {
        CastDeviceSheet(
            title = "Cambiar TV",
            videoUrl = CastManager.currentCastVideo(),
            pageTitle = remember { CastManager.sessionState.value.videoTitle },
            onDeviceSelected = { deviceId, choice ->
                val device = CastManager.getDevice(deviceId)
                val video = CastManager.currentCastVideo()
                if (device != null && video != null) {
                    CastManager.startCast(device, video, choice)
                }
                sheets.showChangeTv = false
                sheets.showRemote = device != null && video != null
            },
            onDismiss = { sheets.showChangeTv = false }
        )
    }

    // Si el cast falla o termina, no queda nada que controlar (como en MainScreen)
    if (sheets.showRemote && data.isCasting) {
        val remote = @Composable {
            val session by CastManager.sessionState.collectAsStateWithLifecycle()
            RemoteControlSheet(
                sessionState = session,
                onDismiss = { sheets.showRemote = false },
                onChangeTv = {
                    if (!data.remoteDocked) sheets.showRemote = false
                    sheets.showChangeTv = true
                },
                docked = data.remoteDocked
            )
        }
        if (data.remoteDocked) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterEnd) { remote() } else remote()
    }
}

@Composable
private fun BrowserDetectedVideosModal(
    sheets: BrowserSheetFlags,
    data: BrowserOverlayData,
    viewModel: BrowserViewModel,
    snackbarHostState: SnackbarHostState,
    actionScope: CoroutineScope,
    askNotificationsThen: (() -> Unit) -> Unit
) {
    val context = LocalContext.current
    DetectedVideosSheet(
        videos = data.detectedVideos,
        selectedUrl = data.detectedVideo?.url,
        onSelectAndAct = { picked ->
            viewModel.selectDetectedVideo(picked.url)
            sheets.showDetectedVideos = false
            askNotificationsThen { viewModel.onCastButton(data.activeHolder.webView.title) }
        },
        onDismiss = { sheets.showDetectedVideos = false },
        onAddToQueue = { picked ->
            viewModel.onAddToQueue(data.activeHolder.webView.title, baseVideo = picked, tabId = data.resolvedTabId)
        },
        onRemoveVideo = { picked -> viewModel.removeDetectedVideo(picked.url, data.resolvedTabId) },
        onClearAll = {
            viewModel.clearDetectedVideos(data.resolvedTabId)
            sheets.showDetectedVideos = false
        },
        onOpenExternal = { picked ->
            openVideoExternally(context, picked) {
                actionScope.launch {
                    snackbarHostState.currentSnackbarData?.dismiss()
                    snackbarHostState.showSnackbar("No hay un reproductor externo instalado (como VLC)")
                }
            }
        },
        onCopyUrl = { picked ->
            copyVideoUrl(context, picked)
            actionScope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                snackbarHostState.showSnackbar("Enlace copiado")
            }
        },
        onProbeVideo = { picked -> withContext(Dispatchers.IO) { CastManager.probeStreamSummary(picked) } }
    )
}

@Composable
internal fun BrowserFullscreenOverlay(
    view: View,
    onDismiss: () -> Unit
) {
    // El video de la página en pantalla completa, por encima de todo; Atrás vuelve a la página
    BackHandler(onBack = onDismiss)
    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        key(view) {
            AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
        }
    }
}

private fun openVideoExternally(context: Context, picked: VideoUrl, onNotFound: () -> Unit) {
    val mime = when (picked.type) {
        StreamType.HLS -> "application/x-mpegURL"
        StreamType.DASH -> "application/dash+xml"
        StreamType.MP4 -> "video/mp4"
        else -> "video/*"
    }
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(picked.url.toUri(), mime)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        onNotFound()
    }
}

private fun copyVideoUrl(context: Context, picked: VideoUrl) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("Enlace de video", picked.url))
}
