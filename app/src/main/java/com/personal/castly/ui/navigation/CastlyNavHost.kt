package com.personal.castly.ui.navigation

import android.widget.Toast
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.navArgument
import com.personal.castly.cast.CastManager
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.LocalMediaReader
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.ui.browser.BrowserScreen
import com.personal.castly.ui.cast.CastDeviceSheet
import com.personal.castly.ui.main.MainScreen
import com.personal.castly.ui.tour.LocalTour
import com.personal.castly.ui.tour.TourOverlay
import com.personal.castly.ui.tour.TourSeen
import com.personal.castly.ui.tour.TourState
import com.personal.castly.ui.tour.TourStep
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Rutas de navegación de la app */
object Routes {
    const val MAIN = "main"
    const val BROWSER = "browser"
    const val BROWSER_URL_ARG = "url"
    const val BROWSER_WITH_URL = "$BROWSER?$BROWSER_URL_ARG={$BROWSER_URL_ARG}"

    /** Navigation decodifica los argumentos con Uri.decode: hay que encodear con Uri.encode y no volver a decodificar. */
    fun browser(url: String?): String =
        if (url == null) BROWSER else "$BROWSER?$BROWSER_URL_ARG=${android.net.Uri.encode(url)}"
}

/**
 * @param sharedUrl link que llegó por "Compartir" desde otra app y todavía no se abrió.
 * @param onSharedUrlOpened avisa que ya se abrió, para no reabrirlo al rotar.
 * @param sharedVideoUri video local recibido por "Compartir" o "Abrir con" para enviarlo directo.
 * @param onSharedVideoHandled avisa que el video compartido ya fue procesado.
 */
@Composable
fun CastlyNavHost(
    navController: NavHostController,
    sharedUrl: String? = null,
    onSharedUrlOpened: () -> Unit = {},
    sharedVideoUri: String? = null,
    onSharedVideoHandled: () -> Unit = {}
) {
    val context = LocalContext.current
    val onboardingCompleted by AppSettings.onboardingCompleted.collectAsStateWithLifecycle()
    val currentEntry by navController.currentBackStackEntryAsState()
    val route = currentEntry?.destination?.route

    // La visita sigue en el mismo paso si se rota la pantalla o Android recrea la app
    val tour = remember { TourState() }
    var savedTourStep by rememberSaveable { mutableStateOf<String?>(null) }
    var tourHandled by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (tourHandled) {
            tour.restore(TourStep.entries.find { it.name == savedTourStep })
        } else {
            tourHandled = true
            if (!onboardingCompleted) tour.start()
        }
        snapshotFlow { tour.step }.collect { savedTourStep = it?.name }
    }
    var pendingSharedVideo by remember { mutableStateOf<VideoUrl?>(null) }

    // "Abrir directo en el navegador": el inicio queda debajo, así "atrás" vuelve a él.
    // rememberSaveable evita reabrirlo al rotar o al volver de segundo plano.
    var startupHandled by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!startupHandled) {
            startupHandled = true
            if (sharedUrl == null && sharedVideoUri == null && AppSettings.openBrowserOnStart.value && onboardingCompleted) {
                navController.navigate(Routes.browser(null))
            }
        }
    }

    LaunchedEffect(sharedUrl) {
        if (sharedUrl != null) {
            // Si ya había un navegador abierto se reemplaza: no se apilan dos WebViews
            navController.navigate(Routes.browser(sharedUrl)) {
                popUpTo(Routes.MAIN)
            }
            onSharedUrlOpened()
        }
    }

    LaunchedEffect(sharedVideoUri) {
        // Avisar que se atendió pone la clave en null y cancela este efecto: va al final de cada salida
        val uri = sharedVideoUri ?: return@LaunchedEffect
        val source = withContext(Dispatchers.IO) { LocalMediaReader.openMediaSource(context, uri) }
        if (source == null) {
            Toast.makeText(context, "No se pudo abrir el video compartido", Toast.LENGTH_LONG).show()
            onSharedVideoHandled()
            return@LaunchedEffect
        }
        val video = VideoUrl(
            url = uri,
            type = StreamType.MP4,
            title = source.displayName ?: "Video compartido"
        )
        val autoDevice = if (AppSettings.castToLastTv.value) {
            withContext(Dispatchers.IO) { CastManager.lastTvIfReachable() }
        } else {
            null
        }
        if (autoDevice != null) {
            CastManager.startCast(autoDevice, video)
            Toast.makeText(context, "Enviando a ${autoDevice.friendlyName}", Toast.LENGTH_SHORT).show()
        } else {
            pendingSharedVideo = video
        }
        onSharedVideoHandled()
    }

    CompositionLocalProvider(LocalTour provides tour) {
        NavHost(
            navController = navController,
            startDestination = Routes.MAIN
        ) {
            composable(
                route = Routes.MAIN,
                exitTransition = { slideOutHorizontally(tween(240)) { -it / 4 } + fadeOut(tween(180)) },
                popEnterTransition = { slideInHorizontally(tween(240)) { -it / 4 } + fadeIn(tween(200)) }
            ) {
                MainScreen(onOpenUrl = { url -> navController.navigate(Routes.browser(url)) })
            }

            composable(
                route = Routes.BROWSER_WITH_URL,
                arguments = listOf(
                    navArgument(Routes.BROWSER_URL_ARG) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    }
                ),
                enterTransition = { slideInHorizontally(tween(260)) { it / 2 } + fadeIn(tween(200)) },
                popExitTransition = { slideOutHorizontally(tween(240)) { it / 2 } + fadeOut(tween(180)) }
            ) { backStackEntry ->
                val url = backStackEntry.arguments?.getString(Routes.BROWSER_URL_ARG)

                BrowserScreen(
                    initialUrl = url,
                    onNavigateUp = { navController.navigateUp() }
                )
            }
        }
    }

    if (tour.step != null) {
        val session by CastManager.sessionState.collectAsStateWithLifecycle()
        val atHome = route == Routes.MAIN
        val seen = TourSeen(
            browserOpen = route == Routes.BROWSER_WITH_URL,
            videoFound = tour.videoFound,
            casting = session.isCasting,
            barTapped = tour.barTapped
        )
        LaunchedEffect(seen, tour.step) { if (route != null) tour.update(seen) }
        TourOverlay(tour = tour, atHome = atHome)
    }

    pendingSharedVideo?.let { sharedVideo ->
        CastDeviceSheet(
            videoUrl = sharedVideo,
            pageTitle = sharedVideo.title,
            onDeviceSelected = { deviceId, choice ->
                CastManager.getDevice(deviceId)?.let { device ->
                    CastManager.startCast(device, sharedVideo, choice)
                }
                pendingSharedVideo = null
            },
            onDismiss = { pendingSharedVideo = null }
        )
    }
}
