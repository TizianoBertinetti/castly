package com.personal.castly

import android.app.Application
import com.personal.castly.core.adblocker.AdBlockEngine
import com.personal.castly.data.history.CastHistory
import com.personal.castly.data.settings.AppSettings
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

        // Precargamos el AdBlockEngine en background.
        // Esto tarda ~200-400ms en el G56; al momento en que el usuario
        // toca el primer sitio, la lista ya está lista en memoria.
        applicationScope.launch {
            AdBlockEngine.initialize(applicationContext)
        }

        // Inicializamos el CastManager para tener acceso al contexto de aplicación
        // para lanzar el servicio de Proxy Local si fuera necesario.
        com.personal.castly.cast.CastManager.init(this)
    }
}
