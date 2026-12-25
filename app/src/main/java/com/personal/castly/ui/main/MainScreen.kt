package com.personal.castly.ui.main

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.personal.castly.cast.CastManager
import com.personal.castly.core.update.UpdateChecker
import com.personal.castly.ui.cast.CastDeviceSheet
import com.personal.castly.ui.cast.RemoteControlSheet
import com.personal.castly.ui.components.MiniPlayer
import com.personal.castly.ui.components.fitsRemotePanel
import com.personal.castly.ui.components.usesSideNavigation
import com.personal.castly.ui.home.HomeScreen
import com.personal.castly.ui.settings.SettingsScreen
import com.personal.castly.ui.theme.Castly
import com.personal.castly.ui.tour.LocalTour
import com.personal.castly.ui.tour.TourStep
import com.personal.castly.ui.tour.TourTarget
import com.personal.castly.ui.tour.tourTarget
import kotlinx.coroutines.launch

private enum class MainTab(val label: String, val icon: ImageVector) {
    INICIO("Inicio", Icons.Default.Home),
    AJUSTES("Ajustes", Icons.Default.Settings)
}

/**
 * Pantalla principal con pestañas. El mini player queda arriba de la barra en todas,
 * así el cast se controla sin entrar al navegador.
 * @param onOpenUrl abre el navegador; null = página de inicio del buscador.
 */
@Composable
fun MainScreen(onOpenUrl: (String?) -> Unit) {
    var tab by rememberSaveable { mutableStateOf(MainTab.INICIO) }
    var showRemote by remember { mutableStateOf(false) }
    var showChangeTv by remember { mutableStateOf(false) }
    val tour = LocalTour.current
    LaunchedEffect(tour.step) {
        // Lo que señala la visita está en Inicio (se puede empezar desde Ajustes)
        if (tour.step in listOf(TourStep.WIFI, TourStep.SEARCH, TourStep.SOURCES)) tab = MainTab.INICIO
    }
    val newVersion by UpdateChecker.newVersion.collectAsStateWithLifecycle()
    val castSession by CastManager.sessionState.collectAsStateWithLifecycle()
    val castFailure by CastManager.failure.collectAsStateWithLifecycle()
    LaunchedEffect(castSession.isCasting) {
        if (!castSession.isCasting) showRemote = false
    }
    LaunchedEffect(castFailure) {
        if (castFailure != null) showRemote = false
    }
    val tabs = MainTab.entries
    val stateHolder = rememberSaveableStateHolder()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val showSnackbar: (String) -> Unit = { message ->
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message)
        }
    }

    val sideNavigation = usesSideNavigation()
    // En una tablet el control remoto queda fijo al costado
    val fitsPanel = fitsRemotePanel()
    LaunchedEffect(castSession.isCasting, fitsPanel) {
        if (castSession.isCasting && fitsPanel && tour.step == null) showRemote = true
    }
    val remoteDocked = fitsPanel && showRemote && castSession.isCasting && tour.step == null
    val remote = @Composable {
        RemoteControlSheet(
            sessionState = castSession,
            onDismiss = { showRemote = false },
            onChangeTv = {
                if (!remoteDocked) showRemote = false
                showChangeTv = true
            },
            docked = remoteDocked
        )
    }
    // La barra y el panel ya dejan libre su costado (cámara, botones del sistema)
    val sides = WindowInsets.safeDrawing
    val consumed = WindowInsets(0)
        .let { if (sideNavigation) it.union(sides.only(WindowInsetsSides.Start)) else it }
        .let { if (remoteDocked) it.union(sides.only(WindowInsetsSides.End)) else it }

    Row(modifier = Modifier.fillMaxSize()) {
        if (sideNavigation) {
            NavigationRail(containerColor = Castly.colors.bar, windowInsets = sides.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start)) {
                Spacer(Modifier.height(8.dp))
                tabs.forEach { item ->
                    NavigationRailItem(
                        selected = tab == item,
                        onClick = { tab = item },
                        icon = { TabIcon(item, newVersion != null) },
                        label = { Text(item.label) },
                        colors = NavigationRailItemDefaults.colors(
                            selectedIconColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            selectedTextColor = MaterialTheme.colorScheme.onSurface,
                            indicatorColor = MaterialTheme.colorScheme.secondaryContainer,
                            unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                        ),
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                }
            }
            VerticalDivider(thickness = 1.dp, color = Castly.colors.divider)
        }
        Scaffold(
            modifier = Modifier
                .weight(1f)
                .consumeWindowInsets(consumed),
            contentWindowInsets = WindowInsets(0), // cada pestaña maneja la barra de estado (el encabezado va por detrás)
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                Column {
                    AnimatedVisibility(visible = castSession.isCasting && !remoteDocked) {
                        MiniPlayer(
                            sessionState = castSession,
                            onPlayPause = { if (castSession.isPlaying) CastManager.pause() else CastManager.play() },
                            onStop = { CastManager.stop() },
                            onClick = {
                                tour.onBarTapped()
                                showRemote = true
                            },
                            modifier = Modifier.tourTarget(TourTarget.MINI_PLAYER)
                        )
                    }
                    if (sideNavigation) {
                        Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
                    } else {
                        HorizontalDivider(thickness = 1.dp, color = Castly.colors.divider)
                        NavigationBar(containerColor = Castly.colors.bar) {
                            tabs.forEach { item ->
                                NavigationBarItem(
                                    selected = tab == item,
                                    onClick = { tab = item },
                                    icon = { TabIcon(item, newVersion != null) },
                                    label = { Text(item.label) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                        selectedTextColor = MaterialTheme.colorScheme.onSurface,
                                        indicatorColor = MaterialTheme.colorScheme.secondaryContainer,
                                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                )
                            }
                        }
                    }
                }
            }
        ) { padding ->
            Box(modifier = Modifier.fillMaxSize().padding(padding)) {
                AnimatedContent(
                    targetState = tab,
                    transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(140)) },
                    label = "mainTab"
                ) { currentTab ->
                    stateHolder.SaveableStateProvider(currentTab.name) {
                        when (currentTab) {
                            MainTab.INICIO -> HomeScreen(
                                onOpenUrl = onOpenUrl,
                                onShowSnackbar = showSnackbar
                            )
                            MainTab.AJUSTES -> SettingsScreen(
                                onOpenUrl = onOpenUrl,
                                onShowSnackbar = showSnackbar
                            )
                        }
                    }
                }
            }
        }
        if (remoteDocked) remote()
    }

    if (showRemote && castSession.isCasting && !remoteDocked) remote()

    if (showChangeTv) {
        CastDeviceSheet(
            title = "Cambiar TV",
            videoUrl = CastManager.currentCastVideo(),
            pageTitle = castSession.videoTitle,
            onDeviceSelected = { deviceId, choice ->
                val device = CastManager.getDevice(deviceId)
                val video = CastManager.currentCastVideo()
                if (device != null && video != null) {
                    CastManager.startCast(device, video, choice)
                }
                showChangeTv = false
                showRemote = device != null && video != null
            },
            onDismiss = { showChangeTv = false }
        )
    }
}

@Composable
private fun TabIcon(item: MainTab, newVersion: Boolean) {
    // Aviso discreto de versión nueva: un punto sobre Ajustes
    if (item == MainTab.AJUSTES && newVersion) {
        BadgedBox(badge = { Badge() }) { Icon(item.icon, contentDescription = "Hay una versión nueva") }
    } else {
        Icon(item.icon, contentDescription = null)
    }
}
