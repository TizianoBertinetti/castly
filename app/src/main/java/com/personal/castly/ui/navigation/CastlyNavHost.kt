package com.personal.castly.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.ui.browser.BrowserScreen
import com.personal.castly.ui.main.MainScreen
import com.personal.castly.ui.onboarding.OnboardingScreen

/** Rutas de navegación de la app */
object Routes {
    const val MAIN = "main"
    const val ONBOARDING = "onboarding"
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
 */
@Composable
fun CastlyNavHost(
    navController: NavHostController,
    sharedUrl: String? = null,
    onSharedUrlOpened: () -> Unit = {}
) {
    val onboardingCompleted by AppSettings.onboardingCompleted.collectAsStateWithLifecycle()

    // "Abrir directo en el navegador": el inicio queda debajo, así "atrás" vuelve a él.
    // rememberSaveable evita reabrirlo al rotar o al volver de segundo plano.
    var startupHandled by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!startupHandled) {
            startupHandled = true
            if (sharedUrl == null && AppSettings.openBrowserOnStart.value && onboardingCompleted) {
                navController.navigate(Routes.browser(null))
            }
        }
    }

    LaunchedEffect(sharedUrl) {
        if (sharedUrl != null) {
            // Si ya había un navegador abierto se reemplaza: no se apilan dos WebViews
            navController.navigate(Routes.browser(sharedUrl)) {
                popUpTo(if (onboardingCompleted) Routes.MAIN else Routes.ONBOARDING)
            }
            onSharedUrlOpened()
        }
    }

    NavHost(
        navController = navController,
        startDestination = if (onboardingCompleted) Routes.MAIN else Routes.ONBOARDING
    ) {
        composable(Routes.ONBOARDING) {
            OnboardingScreen(
                onFinish = {
                    AppSettings.setOnboardingCompleted(true)
                    navController.navigate(Routes.MAIN) {
                        popUpTo(Routes.ONBOARDING) { inclusive = true }
                    }
                }
            )
        }

        composable(Routes.MAIN) {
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
            )
        ) { backStackEntry ->
            val url = backStackEntry.arguments?.getString(Routes.BROWSER_URL_ARG)

            BrowserScreen(
                initialUrl = url,
                onNavigateUp = { navController.navigateUp() }
            )
        }
    }
}
