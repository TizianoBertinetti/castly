package com.personal.castly.ui.main

import com.personal.castly.BuildConfig
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.personal.castly.cast.CastManager
import com.personal.castly.ui.cast.RemoteControlSheet
import com.personal.castly.ui.components.MiniPlayer
import com.personal.castly.ui.home.HomeScreen
import com.personal.castly.ui.settings.SettingsScreen
import com.personal.castly.ui.theme.Castly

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
    val castSession by CastManager.sessionState.collectAsStateWithLifecycle()
    val tabs = MainTab.entries
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val showSnackbar: (String) -> Unit = { message ->
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message)
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0), // cada pestaña maneja la barra de estado (el encabezado va por detrás)
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            Column {
                AnimatedVisibility(visible = castSession.isCasting) {
                    MiniPlayer(
                        sessionState = castSession,
                        onPlayPause = { if (castSession.isPlaying) CastManager.pause() else CastManager.play() },
                        onStop = { CastManager.stop() },
                        onClick = { showRemote = true }
                    )
                }
                NavigationBar(containerColor = Castly.colors.bar) {
                    tabs.forEach { item ->
                        NavigationBarItem(
                            selected = tab == item,
                            onClick = { tab = item },
                            icon = { Icon(item.icon, contentDescription = null) },
                            label = { Text(item.label) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = MaterialTheme.colorScheme.onPrimary,
                                selectedTextColor = MaterialTheme.colorScheme.onSurface,
                                indicatorColor = MaterialTheme.colorScheme.primary,
                                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        )
                    }
                }
            }
        }
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            when (tab) {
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

    if (showRemote && castSession.isCasting) {
        RemoteControlSheet(sessionState = castSession, onDismiss = { showRemote = false })
    }
}
