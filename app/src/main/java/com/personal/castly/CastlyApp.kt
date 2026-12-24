package com.personal.castly

import android.app.Application
import android.content.ComponentCallbacks2
import com.personal.castly.core.adblocker.AdBlockEngine
import com.personal.castly.core.stream.VideoThumbnailFetcher
import com.personal.castly.core.update.UpdateChecker
import com.personal.castly.data.favicons.FaviconStore
import com.personal.castly.data.history.CastHistory
import com.personal.castly.data.history.CastQueue
import com.personal.castly.data.history.SeriesChoices
import com.personal.castly.data.history.SiteHealth
import com.personal.castly.data.iptv.IptvStore
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.ui.quick.CastWidget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Application class. Responsabilidades:
 * 1. Iniciar la carga de blocklists en background al arrancar la app.
 * 2. Proveer scope global para tareas de inicialización.
 */
class CastlyApp : Application() {

    /** Scope con SupervisorJob: si una coroutine falla, no cancela las demás */
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        AppSettings.init(this)
        CastHistory.init(this)
        CastQueue.init(this)
        SeriesChoices.init(this)
        SiteHealth.init(this)
        IptvStore.init(this)
        FaviconStore.init(this)

        // Precargamos el AdBlockEngine en background.
        // Esto tarda ~200-400ms en el G56; al momento en que el usuario
        // toca el primer sitio, la lista ya está lista en memoria.
        applicationScope.launch {
            AdBlockEngine.initialize(applicationContext)
        }
        applicationScope.launch(Dispatchers.IO) {
            VideoThumbnailFetcher.cleanupOrphanTempFiles(applicationContext)
        }
        applicationScope.launch(Dispatchers.IO) { UpdateChecker.check() }


        // Inicializamos el CastManager para tener acceso al contexto de aplicación
        // para lanzar el servicio de Proxy Local si fuera necesario.
        com.personal.castly.cast.CastManager.init(this)
        applicationScope.launch { CastWidget.follow(applicationContext) }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            VideoThumbnailFetcher.clearMemoryCache()
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            FaviconStore.clearMemoryCache()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        VideoThumbnailFetcher.clearMemoryCache()
        FaviconStore.clearMemoryCache()
    }
}
