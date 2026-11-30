package com.personal.castly.ui.browser

import com.personal.castly.ui.theme.Castly
import android.annotation.SuppressLint
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.personal.castly.cast.CastManager
import com.personal.castly.cast.SsdpDiscovery
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.personal.castly.core.sniffer.BrowserIdentity
import com.personal.castly.core.sniffer.RequestLog
import com.personal.castly.core.sniffer.VideoSnifferClient
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.ui.cast.CastDeviceSheet
import com.personal.castly.ui.cast.RemoteControlSheet
import com.personal.castly.ui.components.MiniPlayer

// RestrictedApi: androidx.webkit marca REQUESTED_WITH_HEADER_ALLOW_LIST como interna (la API está
// deprecada), pero sigue siendo la única forma de no mandar X-Requested-With; en WebViews que ya no
// la tienen, isFeatureSupported da false y no se hace nada.
@SuppressLint("SetJavaScriptEnabled", "RestrictedApi")
@Composable
fun BrowserScreen(
    initialUrl: String?,
    onNavigateUp: () -> Unit,
    viewModel: BrowserViewModel = viewModel()
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val isFavorite by viewModel.isCurrentUrlFavorite.collectAsStateWithLifecycle()
    val detectedVideo by viewModel.detectedVideo.collectAsStateWithLifecycle()
    val resolving by viewModel.resolving.collectAsStateWithLifecycle()
    val checkingTv by viewModel.checkingTv.collectAsStateWithLifecycle()
    // Android 13+: la notificación del cast (con sus botones) necesita permiso. Se pide al primer envío,
    // que es cuando hace falta (NP-13); si se niega, el cast anda igual.
    var pendingAfterPermission by remember { mutableStateOf<(() -> Unit)?>(null) }
    val notificationPermission = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { pendingAfterPermission?.invoke(); pendingAfterPermission = null }
    fun askNotificationsThen(action: () -> Unit) {
        val needed = android.os.Build.VERSION.SDK_INT >= 33 && androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.POST_NOTIFICATIONS
        ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        if (needed) {
            pendingAfterPermission = action
            notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        } else {
            action()
        }
    }
    val castSession by CastManager.sessionState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var showCastSheet by remember { mutableStateOf(false) }
    var showRemoteSheet by remember { mutableStateOf(false) }
    var showRequestLog by remember { mutableStateOf(false) }
    val diagnostics by AppSettings.diagnosticsMode.collectAsStateWithLifecycle()
    LaunchedEffect(diagnostics) { RequestLog.enabled = diagnostics }

    // Si el proceso de render del WebView se cae, se arma uno nuevo (C-7) y se vuelve a la misma página
    var renderGeneration by remember { mutableIntStateOf(0) }
    var restoreUrl by remember { mutableStateOf<String?>(null) }
    // Pantalla completa del player de la página (UI-FS)
    var fullscreenView by remember { mutableStateOf<View?>(null) }
    var fullscreenCallback by remember { mutableStateOf<WebChromeClient.CustomViewCallback?>(null) }

    val webView = remember(renderGeneration) {
        WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                loadWithOverviewMode = true
                useWideViewPort = true
                // S-3: compatibilidad (imágenes y video HTTP sí; scripts HTTP en páginas HTTPS no)
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                mediaPlaybackRequiresUserGesture = false

                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = false

                // Chrome real del celular, sin las marcas de WebView (ver BrowserIdentity)
                userAgentString = BrowserIdentity.userAgent(context)
            }
            // El WebView manda "X-Requested-With: com.personal.castly" en cada pedido: delata que es
            // una app y varios CDNs de deportes lo usan para bloquear. Se manda a ningún origen.
            if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                @Suppress("DEPRECATION")
                WebSettingsCompat.setRequestedWithHeaderOriginAllowList(settings, emptySet())
            }
            // Los players viven en iframes de otro dominio (a menudo detrás de Cloudflare) y sin
            // cookies de terceros no pasan el desafío anti-bot ni guardan la sesión.
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

            webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView?, isDialog: Boolean,
                    isUserGesture: Boolean, resultMsg: android.os.Message?
                ): Boolean {
                    // Las ventanas que abre la página solas son popups de publicidad y no se abren. Un link
                    // con target=_blank que tocó el usuario sí: se abre acá mismo (UI-Blank).
                    val hit = view?.hitTestResult
                    if (isUserGesture && hit?.type == WebView.HitTestResult.SRC_ANCHOR_TYPE) {
                        hit.extra?.takeIf { it.startsWith("http") }?.let { view.loadUrl(it) }
                    }
                    return false
                }

                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    fullscreenCallback?.onCustomViewHidden()
                    fullscreenView = view
                    fullscreenCallback = callback
                }

                override fun onHideCustomView() {
                    fullscreenView = null
                    fullscreenCallback = null
                }
            }

            val snifferClient = VideoSnifferClient(
                onVideoDetected = { videoUrl -> viewModel.onVideoDetected(videoUrl) },
                onPageStateChanged = { state -> viewModel.onPageStateChanged(state) },
                onAudioOnly = { url -> viewModel.onAudioOnly(url) },
                onSubtitleDetected = { track -> viewModel.onSubtitleDetected(track) },
                onUnsupportedPlayer = { viewModel.onUnsupportedPlayer() },
                onRenderGone = { lastUrl ->
                    restoreUrl = lastUrl
                    renderGeneration++
                }
            )
            webViewClient = snifferClient
            addJavascriptInterface(snifferClient.AndroidBridge(), "AndroidBridge")
            snifferClient.installDocumentStartScripts(this)
            snifferClient.installServiceWorkerClient()
        }
    }

    LaunchedEffect(initialUrl, renderGeneration) {
        if (webView.url == null) {
            webView.loadUrl(restoreUrl ?: initialUrl ?: AppSettings.searchEngine.value.homeUrl)
        }
    }

    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            when (event) {
                is BrowserEvent.ShowError -> snackbarHostState.showSnackbar(event.message, withDismissAction = true, duration = SnackbarDuration.Long)
                is BrowserEvent.ChooseTv -> showCastSheet = true
                is BrowserEvent.SentToLastTv -> {
                    showRemoteSheet = true
                    val result = snackbarHostState.showSnackbar("Enviando a ${event.deviceName}", actionLabel = "Cambiar TV", duration = SnackbarDuration.Long)
                    if (result == SnackbarResult.ActionPerformed) {
                        showRemoteSheet = false
                        showCastSheet = true
                    }
                }
                is BrowserEvent.StartCasting -> {
                    val device = SsdpDiscovery.getDevice(event.deviceId)
                    if (device == null) {
                        snackbarHostState.showSnackbar("El TV ya no está disponible, volvé a buscarlo")
                    } else {
                        // En el scope del CastManager: salir del navegador no debe cortar el cast a mitad
                        CastManager.startCast(device, event.video, event.choice)
                    }
                }
            }
        }
    }

    BackHandler(enabled = uiState.canGoBack) {
        webView.goBack()
    }

    DisposableEffect(webView) {
        onDispose {
            webView.stopLoading()
            webView.destroy()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .safeDrawingPadding()
    ) {
        // La página ocupa todo el alto disponible; el botón de castear y los avisos flotan
        // sobre ella (no sobre la barra de abajo, donde tapaban la estrella y recargar).
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            key(renderGeneration) {
                AndroidView(factory = { webView }, modifier = Modifier.fillMaxSize())
            }

            if (uiState.isLoading) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(3.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = Castly.colors.divider
                )
            }

            // Versión sin scope: dentro del Box, la de ColumnScope del Column de afuera no aplica
            androidx.compose.animation.AnimatedVisibility(
                visible = detectedVideo != null,
                enter = scaleIn(animationSpec = tween(300, easing = FastOutSlowInEasing)) + fadeIn(),
                exit = scaleOut() + fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp)
            ) {
                // Con algo ya en la tele, el video de esta página va a la cola
                if (castSession.isCasting) QueueFab(onClick = { viewModel.onAddToQueue(webView.title) })
                else CastFab(busy = checkingTv, onClick = { askNotificationsThen { viewModel.onCastButton(webView.title) } })
            }

            // YouTube & co.: sacar el stream tarda uno o dos segundos
            androidx.compose.animation.AnimatedVisibility(
                visible = resolving && detectedVideo == null,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp)
            ) {
                Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh, shadowElevation = 4.dp) {
                    Row(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp), color = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.width(10.dp))
                        Text("Buscando el video…", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }

            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }

        AnimatedVisibility(visible = castSession.isCasting) {
            MiniPlayer(
                sessionState = castSession,
                onPlayPause = { if (castSession.isPlaying) CastManager.pause() else CastManager.play() },
                onStop = { CastManager.stop() },
                onClick = { showRemoteSheet = true }
            )
        }

        BrowserBottomBar(
            url = uiState.currentUrl,
            isLoading = uiState.isLoading,
            canGoBack = uiState.canGoBack,
            canGoForward = uiState.canGoForward,
            isFavorite = isFavorite,
            onBack = { webView.goBack() },
            onForward = { webView.goForward() },
            onRefresh = { webView.reload() },
            onStop = { webView.stopLoading() },
            onNavigate = { newUrl -> webView.loadUrl(newUrl) },
            onHome = onNavigateUp,
            onToggleFavorite = { viewModel.toggleFavorite(webView.title ?: "Página web") },
            onShowRequestLog = if (diagnostics) ({ showRequestLog = true }) else null
        )
    }

    if (showCastSheet) {
        CastDeviceSheet(
            videoUrl = detectedVideo,
            pageTitle = webView.title,
            onDeviceSelected = { deviceId, choice ->
                viewModel.onCastDeviceSelected(deviceId, webView.title, choice)
                showCastSheet = false
                showRemoteSheet = true
            },
            onDismiss = { showCastSheet = false }
        )
    }

    if (showRequestLog) {
        RequestLogSheet(pageUrl = webView.url, onDismiss = { showRequestLog = false })
    }

    // Si el cast falla o termina, no queda nada que controlar (como en MainScreen)
    if (showRemoteSheet && castSession.isCasting) {
        RemoteControlSheet(
            sessionState = castSession,
            onDismiss = { showRemoteSheet = false }
        )
    }

    // El video de la página en pantalla completa, por encima de todo; Atrás vuelve a la página
    fullscreenView?.let { view ->
        BackHandler { fullscreenCallback?.onCustomViewHidden() }
        Box(modifier = Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black)) {
            AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
        }
    }
}

/** Una sola fila: inicio, atrás, (adelante), dirección, favorito y recargar. */
@Composable
private fun BrowserBottomBar(
    url: String,
    isLoading: Boolean,
    canGoBack: Boolean,
    canGoForward: Boolean,
    isFavorite: Boolean,
    onBack: () -> Unit,
    onForward: () -> Unit,
    onRefresh: () -> Unit,
    onStop: () -> Unit,
    onNavigate: (String) -> Unit,
    onHome: () -> Unit,
    onToggleFavorite: () -> Unit,
    onShowRequestLog: (() -> Unit)?
) {
    Column {
        Box(modifier = Modifier.fillMaxWidth().height(2.dp).background(MaterialTheme.colorScheme.primary))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Castly.colors.bar)
                .padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onHome) {
                Icon(Icons.Default.Home, contentDescription = "Inicio", tint = MaterialTheme.colorScheme.onSurface)
            }
            IconButton(onClick = onBack, enabled = canGoBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Atrás",
                    tint = if (canGoBack) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f)
                )
            }
            AnimatedVisibility(visible = canGoForward) {
                IconButton(onClick = onForward) {
                    Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = "Adelante", tint = MaterialTheme.colorScheme.onSurface)
                }
            }

            var inputText by remember(url) {
                mutableStateOf(url.removePrefix("https://").removePrefix("http://").removePrefix("www."))
            }
            val focusManager = LocalFocusManager.current

            BasicTextField(
                value = inputText,
                onValueChange = { inputText = it },
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    imeAction = ImeAction.Go,
                    keyboardType = KeyboardType.Uri
                ),
                keyboardActions = KeyboardActions(
                    onGo = {
                        focusManager.clearFocus()
                        AppSettings.resolveInput(inputText)?.let(onNavigate)
                    }
                ),
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 4.dp)
                    .background(color = Castly.colors.field, shape = CircleShape)
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            )

            if (onShowRequestLog != null) {
                IconButton(onClick = onShowRequestLog) {
                    Icon(Icons.Default.BugReport, contentDescription = "Pedidos de la página", tint = MaterialTheme.colorScheme.tertiary)
                }
            }
            IconButton(onClick = onToggleFavorite) {
                Icon(
                    imageVector = if (isFavorite) Icons.Default.Star else Icons.Default.StarBorder,
                    contentDescription = if (isFavorite) "Sacar de mis sitios" else "Guardar en mis sitios",
                    tint = if (isFavorite) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = if (isLoading) onStop else onRefresh) {
                Icon(
                    if (isLoading) Icons.Default.Close else Icons.Default.Refresh,
                    contentDescription = if (isLoading) "Detener carga" else "Recargar",
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

/** Late tres veces al aparecer para llamar la atención y después queda quieto. */
@Composable
private fun QueueFab(onClick: () -> Unit) {
    ExtendedFloatingActionButton(
        onClick = onClick,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = CircleShape,
        icon = { Icon(Icons.AutoMirrored.Filled.PlaylistAdd, contentDescription = null) },
        text = { Text("A la cola", fontWeight = FontWeight.Bold) }
    )
}

@Composable
private fun CastFab(busy: Boolean, onClick: () -> Unit) {
    val scale = remember { Animatable(1f) }
    LaunchedEffect(Unit) {
        repeat(3) {
            scale.animateTo(1.08f, tween(350, easing = FastOutSlowInEasing))
            scale.animateTo(1f, tween(350, easing = FastOutSlowInEasing))
        }
    }

    ExtendedFloatingActionButton(
        onClick = onClick,
        containerColor = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
        modifier = Modifier.scale(scale.value),
        shape = CircleShape,
        icon = {
            if (busy) {
                CircularProgressIndicator(
                    color = MaterialTheme.colorScheme.onPrimary, strokeWidth = 2.dp, modifier = Modifier.size(20.dp)
                )
            } else {
                Icon(Icons.Default.Cast, contentDescription = null)
            }
        },
        text = { Text(if (busy) "Buscando la TV…" else "Enviar al TV", fontWeight = FontWeight.Bold) }
    )
}
