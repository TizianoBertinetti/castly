package com.personal.castly.ui.quick

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.view.View
import android.widget.RemoteViews
import com.personal.castly.R
import com.personal.castly.cast.CastManager
import com.personal.castly.cast.CastSessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Lo que muestran el widget y el botón de ajustes rápidos. */
internal data class QuickState(
    val title: String,
    val detail: String,
    val casting: Boolean = false,
    val playing: Boolean = false,
    /** Duplicando la pantalla no hay nada que pausar. */
    val canPause: Boolean = false,
    val canSeek: Boolean = false
) {
    companion object {
        fun of(state: CastSessionState): QuickState {
            if (!state.isCasting) return QuickState("Castly", "Nada en la tele")
            val tv = state.deviceName ?: "la tele"
            if (state.isScreenMirroring) return QuickState("Pantalla del celular", "En $tv", casting = true)
            return QuickState(
                title = state.videoTitle ?: "Video",
                detail = when {
                    state.isBuffering -> "Cargando en $tv…"
                    state.isPlaying -> "En $tv"
                    else -> "En pausa · $tv"
                },
                casting = true, playing = state.isPlaying, canPause = true, canSeek = state.canSeek
            )
        }
    }
}

private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
    context, 0,
    (context.packageManager.getLaunchIntentForPackage(context.packageName) ?: Intent())
        .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED),
    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
)

/** Botón de ajustes rápidos: pausa o sigue el video de la tele; sin video, abre la app. */
class CastTileService : TileService() {

    private var scope: CoroutineScope? = null

    override fun onStartListening() {
        scope?.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { active ->
            active.launch { CastManager.sessionState.map(QuickState::of).distinctUntilChanged().collect(::show) }
        }
    }

    override fun onStopListening() {
        scope?.cancel()
        scope = null
    }

    override fun onDestroy() {
        scope?.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        if (QuickState.of(CastManager.sessionState.value).canPause) {
            CastManager.togglePlayPause()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) startActivityAndCollapse(openApp(this))
        else openLegacy()
    }

    @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated") // La versión con PendingIntent recién existe en Android 14
    private fun openLegacy() {
        val launch = packageManager.getLaunchIntentForPackage(packageName) ?: return
        startActivityAndCollapse(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun show(state: QuickState) {
        val tile = qsTile ?: return
        tile.state = if (state.casting) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.icon = Icon.createWithResource(
            this, when {
                !state.canPause -> R.drawable.ic_stat_castly
                state.playing -> R.drawable.ic_notif_pause
                else -> R.drawable.ic_notif_play
            }
        )
        val action = when {
            !state.canPause -> "Castly"
            state.playing -> "Pausar la tele"
            else -> "Seguir en la tele"
        }
        tile.label = action
        tile.contentDescription = "$action. ${state.title}. ${state.detail}"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) tile.subtitle = if (state.casting) state.title else state.detail
        tile.updateTile()
    }
}

/** Widget de la pantalla de inicio: qué se está viendo y sus controles. */
class CastWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { manager.updateAppWidget(it, build(context, QuickState.of(CastManager.sessionState.value))) }
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_TOGGLE -> CastManager.togglePlayPause()
            ACTION_BACK -> CastManager.skip(-CastManager.SKIP_MS)
            ACTION_FORWARD -> CastManager.skip(CastManager.SKIP_MS)
            ACTION_STOP -> CastManager.stop()
            else -> return super.onReceive(context, intent)
        }
        // Si Android había cerrado la app, el widget seguía mostrando el video anterior
        refresh(context, QuickState.of(CastManager.sessionState.value))
    }

    companion object {
        private const val ACTION_TOGGLE = "com.personal.castly.widget.TOGGLE"
        private const val ACTION_BACK = "com.personal.castly.widget.BACK"
        private const val ACTION_FORWARD = "com.personal.castly.widget.FORWARD"
        private const val ACTION_STOP = "com.personal.castly.widget.STOP"

        /** Mantiene el widget al día mientras la app esté viva; al arrancar borra lo que haya quedado viejo. */
        suspend fun follow(context: Context) {
            CastManager.sessionState.map(QuickState::of).distinctUntilChanged().collect { refresh(context, it) }
        }

        internal fun refresh(context: Context, state: QuickState) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            val component = ComponentName(context, CastWidget::class.java)
            if (manager.getAppWidgetIds(component).isNotEmpty()) manager.updateAppWidget(component, build(context, state))
        }

        internal fun build(context: Context, state: QuickState) = RemoteViews(context.packageName, R.layout.widget_cast).apply {
            setTextViewText(R.id.widget_title, state.title)
            setTextViewText(R.id.widget_detail, state.detail)
            setImageViewResource(R.id.widget_toggle, if (state.playing) R.drawable.ic_notif_pause else R.drawable.ic_notif_play)
            setContentDescription(R.id.widget_toggle, if (state.playing) "Pausar" else "Seguir")
            setViewVisibility(R.id.widget_toggle, visible(state.canPause))
            setViewVisibility(R.id.widget_back, visible(state.canSeek))
            setViewVisibility(R.id.widget_forward, visible(state.canSeek))
            setViewVisibility(R.id.widget_stop, visible(state.casting))
            setOnClickPendingIntent(R.id.widget_root, openApp(context))
            setOnClickPendingIntent(R.id.widget_toggle, action(context, ACTION_TOGGLE))
            setOnClickPendingIntent(R.id.widget_back, action(context, ACTION_BACK))
            setOnClickPendingIntent(R.id.widget_forward, action(context, ACTION_FORWARD))
            setOnClickPendingIntent(R.id.widget_stop, action(context, ACTION_STOP))
        }

        private fun visible(show: Boolean) = if (show) View.VISIBLE else View.GONE

        private fun action(context: Context, name: String) = PendingIntent.getBroadcast(
            context, name.hashCode(), Intent(context, CastWidget::class.java).setAction(name),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }
}
