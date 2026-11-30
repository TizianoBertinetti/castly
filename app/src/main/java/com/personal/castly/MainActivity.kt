package com.personal.castly

import android.content.Intent
import android.os.Bundle
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.navigation.compose.rememberNavController
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.data.settings.AppTheme
import com.personal.castly.ui.cast.CastFailureDialog
import com.personal.castly.ui.navigation.CastlyNavHost
import com.personal.castly.ui.theme.CastlyTheme
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {

    /** Link compartido desde otra app que todavía no se abrió en el navegador. */
    private val sharedUrl = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        // Fondo de arranque del tema guardado (antes de crear la ventana): sin parpadeo en negro
        setTheme(
            when (AppSettings.appTheme.value) {
                AppTheme.COLON -> R.style.Theme_Castly
                AppTheme.LIGHT -> R.style.Theme_Castly_Light
                AppTheme.DARK -> R.style.Theme_Castly_Dark
            }
        )
        super.onCreate(savedInstanceState)
        applySystemBars(AppSettings.appTheme.value)
        // Solo en el arranque real: al recrear la activity el intent sigue siendo el mismo
        if (savedInstanceState == null) handleShare(intent)
        setContent {
            val theme = AppSettings.appTheme.collectAsState().value
            val sharedUrl = sharedUrl.collectAsState().value
            // Cambiar el tema en Ajustes también cambia el color de los íconos de las barras
            LaunchedEffect(theme) { applySystemBars(theme) }
            CastlyTheme(theme) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val navController = rememberNavController()
                    CastlyNavHost(
                        navController = navController,
                        sharedUrl = sharedUrl,
                        onSharedUrlOpened = { this.sharedUrl.value = null }
                    )
                    // Fuera del NavHost: un cast que falla avisa en cualquier pantalla
                    CastFailureDialog()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    /** "Compartir" desde otra app: el link (o, si no trae ninguno, el texto como búsqueda) va al navegador. */
    private fun handleShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        sharedUrl.value = SharedLink.find(text) ?: AppSettings.resolveInput(text)
    }

    /** Íconos oscuros en las barras del sistema solo con el tema Claro; claros en los otros dos. */
    private fun applySystemBars(theme: AppTheme) {
        val style = if (theme == AppTheme.LIGHT) {
            SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        } else {
            SystemBarStyle.dark(Color.TRANSPARENT)
        }
        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
    }
}
