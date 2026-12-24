package com.personal.castly

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.core.content.IntentCompat
import androidx.navigation.compose.rememberNavController
import com.personal.castly.cast.LastTv
import com.personal.castly.core.stream.LocalMediaReader
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.data.settings.AppTheme
import com.personal.castly.ui.cast.CastFailureDialog
import com.personal.castly.ui.navigation.CastlyNavHost
import com.personal.castly.ui.theme.CastlyTheme
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {

    /** Link compartido desde otra app que todavía no se abrió en el navegador. */
    private val sharedUrl = MutableStateFlow<String?>(null)
    /** Video local recibido por "Compartir" o "Abrir con" desde otra app. */
    private val sharedVideoUri = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        // Fondo de arranque del tema guardado (antes de crear la ventana): sin parpadeo en negro
        val initialTheme = AppSettings.appTheme.value
        setTheme(
            when {
                initialTheme == AppTheme.COLON -> R.style.Theme_Castly
                isLightTheme(initialTheme) -> R.style.Theme_Castly_Light
                else -> R.style.Theme_Castly_Dark
            }
        )
        super.onCreate(savedInstanceState)
        applySystemBars(initialTheme)
        // Solo en el arranque real: al recrear la activity el intent sigue siendo el mismo
        if (savedInstanceState == null) handleShare(intent)
        setContent {
            val theme = AppSettings.appTheme.collectAsState().value
            val uiScale = AppSettings.uiScale.collectAsState().value
            val sharedUrl = sharedUrl.collectAsState().value
            val sharedVideo = sharedVideoUri.collectAsState().value
            // Cambiar el tema en Ajustes también cambia el color de los íconos de las barras
            LaunchedEffect(theme) { applySystemBars(theme) }
            CastlyTheme(theme = theme, uiScale = uiScale) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val navController = rememberNavController()
                    CastlyNavHost(
                        navController = navController,
                        sharedUrl = sharedUrl,
                        onSharedUrlOpened = { this.sharedUrl.value = null },
                        sharedVideoUri = sharedVideo,
                        onSharedVideoHandled = { this.sharedVideoUri.value = null }
                    )
                    // Fuera del NavHost: un cast que falla avisa en cualquier pantalla
                    CastFailureDialog()
                }
            }
        }
    }

    override fun onDestroy() {
        // Cerrar la app (no rotarla) olvida la TV elegida: la próxima vez se vuelve a elegir
        if (isFinishing) LastTv.forget()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    /** "Compartir" o "Abrir con" desde otra app: un video local va directo al flujo de envío y el texto al navegador. */
    private fun handleShare(intent: Intent?) {
        if (intent == null) return
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val streamUri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
                if (streamUri != null && acceptSharedVideo(streamUri, intent.type)) return
                val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() ?: return
                sharedUrl.value = SharedLink.find(text) ?: AppSettings.resolveInput(text)
            }
            Intent.ACTION_VIEW -> {
                val dataUri = intent.data ?: return
                acceptSharedVideo(dataUri, intent.type)
            }
        }
    }

    private fun acceptSharedVideo(uri: Uri, intentMime: String?): Boolean {
        val cleanIntentMime = intentMime?.takeIf { !it.equals("*/*", ignoreCase = true) }
        val resolvedMime = cleanIntentMime ?: runCatching { contentResolver.getType(uri) }.getOrNull()
        val resolvedName = LocalMediaReader.displayName(this, uri.toString()) ?: uri.lastPathSegment
        if (!SharedLink.isSupportedSharedVideo(uri.scheme, resolvedMime, resolvedName)) return false
        LocalMediaReader.persistReadPermission(this, uri)
        sharedVideoUri.value = uri.toString()
        return true
    }

    private fun isLightTheme(theme: AppTheme): Boolean = when (theme) {
        AppTheme.LIGHT -> true
        AppTheme.SYSTEM ->
            (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) != Configuration.UI_MODE_NIGHT_YES
        AppTheme.COLON, AppTheme.DARK -> false
    }

    /** Íconos oscuros en las barras del sistema solo cuando el tema activo es claro. */
    private fun applySystemBars(theme: AppTheme) {
        val style = if (isLightTheme(theme)) {
            SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        } else {
            SystemBarStyle.dark(Color.TRANSPARENT)
        }
        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
    }
}
