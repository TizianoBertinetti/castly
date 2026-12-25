package com.personal.castly.ui.settings

import android.app.StatusBarManager
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.BatterySaver
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CheckCircleOutline
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.PrivacyTip
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RemoveModerator
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Widgets
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.personal.castly.BuildConfig
import com.personal.castly.R
import com.personal.castly.cast.CastManager
import com.personal.castly.core.adblocker.AdBlockEngine
import com.personal.castly.core.update.UpdateChecker
import com.personal.castly.data.backup.Backup
import com.personal.castly.data.backup.BackupException
import com.personal.castly.data.history.SiteHealth
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.data.settings.SearchEngine
import com.personal.castly.ui.cast.shareReport
import com.personal.castly.ui.components.BalancedColumns
import com.personal.castly.ui.components.MAX_CONTENT_WIDTH
import com.personal.castly.ui.quick.CastTileService
import com.personal.castly.ui.quick.CastWidget
import com.personal.castly.ui.tour.LocalTour
import java.time.LocalDate
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(
    onOpenUrl: (String) -> Unit,
    onShowSnackbar: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val searchEngine by AppSettings.searchEngine.collectAsStateWithLifecycle()
    val adBlockPausedSites by AppSettings.adBlockPausedSites.collectAsStateWithLifecycle()

    var showEngineDialog by remember { mutableStateOf(false) }
    var licenseTexts by remember { mutableStateOf<String?>(null) }
    var showClearDialog by remember { mutableStateOf(false) }
    var showHelpDialog by remember { mutableStateOf(false) }
    var showLicensesDialog by remember { mutableStateOf(false) }
    var showPausedSitesDialog by remember { mutableStateOf(false) }
    var dataCleared by remember { mutableIntStateOf(0) }

    SettingsSections(
        searchEngine = searchEngine,
        adBlockPausedSitesCount = adBlockPausedSites.size,
        dataCleared = dataCleared,
        onOpenUrl = onOpenUrl,
        onShowSnackbar = onShowSnackbar,
        dialogs = SettingsDialogCallbacks(
            onOpenEngine = { showEngineDialog = true },
            onOpenPausedSites = { showPausedSitesDialog = true },
            onOpenClear = { showClearDialog = true },
            onOpenHelp = { showHelpDialog = true },
            onOpenLicenses = { showLicensesDialog = true }
        )
    )

    if (showEngineDialog) {
        SearchEngineDialog(
            selected = searchEngine,
            onSelect = { engine ->
                AppSettings.setSearchEngine(engine)
                showEngineDialog = false
            },
            onDismiss = { showEngineDialog = false }
        )
    }
    if (showClearDialog) {
        ClearBrowsingDataDialog(
            onCleared = {
                dataCleared++
                showClearDialog = false
                onShowSnackbar("Datos de navegación borrados")
            },
            onDismiss = { showClearDialog = false }
        )
    }
    if (showHelpDialog) {
        HelpDialog(onDismiss = { showHelpDialog = false })
    }
    if (showLicensesDialog) {
        LicensesDialog(
            onShowFullTexts = {
                showLicensesDialog = false
                scope.launch { licenseTexts = withContext(Dispatchers.IO) { readLicenseTexts(context) } }
            },
            onDismiss = { showLicensesDialog = false }
        )
    }
    licenseTexts?.let { texts ->
        LicenseTextsDialog(texts = texts, onDismiss = { licenseTexts = null })
    }
    if (showPausedSitesDialog) {
        PausedSitesDialog(pausedSites = adBlockPausedSites, onDismiss = { showPausedSitesDialog = false })
    }
}

private data class SettingsDialogCallbacks(
    val onOpenEngine: () -> Unit,
    val onOpenPausedSites: () -> Unit,
    val onOpenClear: () -> Unit,
    val onOpenHelp: () -> Unit,
    val onOpenLicenses: () -> Unit
)

@Composable
private fun SettingsSections(
    searchEngine: SearchEngine,
    adBlockPausedSitesCount: Int,
    dataCleared: Int,
    onOpenUrl: (String) -> Unit,
    onShowSnackbar: (String) -> Unit,
    dialogs: SettingsDialogCallbacks
) {
    BalancedColumns(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
            .verticalScroll(rememberScrollState())
            .wrapContentWidth()
            .widthIn(max = MAX_CONTENT_WIDTH)
            .padding(bottom = 24.dp)
    ) {
        Text(
            text = "Ajustes",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 6.dp)
        )

        AppearanceSection()
        StartupSection(searchEngine = searchEngine)
        CastSection(onShowSnackbar = onShowSnackbar)
        QuickAccessSection(onShowSnackbar = onShowSnackbar)
        BackupSection(onShowSnackbar = onShowSnackbar)
        BrowserSection(
            searchEngine = searchEngine,
            adBlockPausedSitesCount = adBlockPausedSitesCount,
            onOpenEngineDialog = dialogs.onOpenEngine,
            onOpenPausedSitesDialog = dialogs.onOpenPausedSites,
            onOpenClearDialog = dialogs.onOpenClear,
            onShowSnackbar = onShowSnackbar
        )
        MostUsedSitesSection(dataCleared = dataCleared, onOpenUrl = onOpenUrl)
        AdvancedSection(onShowSnackbar = onShowSnackbar)
        AboutSection(
            onOpenUrl = onOpenUrl,
            onOpenHelpDialog = dialogs.onOpenHelp,
            onOpenLicensesDialog = dialogs.onOpenLicenses
        )
    }
}

@Composable
private fun AppearanceSection() {
    val appTheme by AppSettings.appTheme.collectAsStateWithLifecycle()
    val uiScale by AppSettings.uiScale.collectAsStateWithLifecycle()

    SettingsGroup("Apariencia") {
        ThemeCardsSelector(
            selected = appTheme,
            onSelect = AppSettings::setAppTheme,
            modifier = Modifier.padding(12.dp)
        )
        GroupDivider()
        UiScaleSelector(
            selected = uiScale,
            onSelect = AppSettings::setUiScale,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)
        )
    }
}

@Composable
private fun StartupSection(searchEngine: SearchEngine) {
    val openBrowserOnStart by AppSettings.openBrowserOnStart.collectAsStateWithLifecycle()

    SettingsGroup("Al abrir la app") {
        SwitchRow(
            title = "Abrir directo en el navegador",
            subtitle = "Saltea el inicio y arranca en la página de ${searchEngine.displayName}.",
            checked = openBrowserOnStart,
            onCheckedChange = AppSettings::setOpenBrowserOnStart,
            leadingIcon = Icons.Default.OpenInBrowser
        )
    }
}

@Composable
private fun CastSection(onShowSnackbar: (String) -> Unit) {
    val context = LocalContext.current
    val castToLastTv by AppSettings.castToLastTv.collectAsStateWithLifecycle()
    val volumeKeysControlTv by AppSettings.volumeKeysControlTv.collectAsStateWithLifecycle()
    val autoNextEpisode by AppSettings.autoNextEpisode.collectAsStateWithLifecycle()
    val subtitles by AppSettings.subtitlesEnabled.collectAsStateWithLifecycle()
    val lowLatencyLive by AppSettings.lowLatencyLive.collectAsStateWithLifecycle()
    val batteryUnrestricted = rememberBatteryUnrestricted(context)

    SettingsGroup("Envío al TV") {
        SwitchRow(
            title = "Mandar directo a la última TV",
            subtitle = "Si usaste una tele hace menos de 30 minutos y está prendida, el botón de enviar la usa sin preguntar. Al cerrar la app se vuelve a elegir. Para cambiarla, tocá \"Cambiar TV\" en el control remoto.",
            checked = castToLastTv,
            onCheckedChange = AppSettings::setCastToLastTv,
            leadingIcon = Icons.Default.Tv
        )
        GroupDivider()
        SwitchRow(
            title = "Siguiente episodio automático",
            subtitle = "Al terminar un capítulo, busca el próximo en la misma página y lo manda al TV. Si hay videos en la cola, van primero.",
            checked = autoNextEpisode,
            onCheckedChange = AppSettings::setAutoNextEpisode,
            leadingIcon = Icons.Default.SkipNext
        )
        GroupDivider()
        SwitchRow(
            title = "Botones de volumen para el TV",
            subtitle = "Mientras enviás un video, los botones de volumen del celular suben y bajan el TV. Apagalo para que manejen el celular.",
            checked = volumeKeysControlTv,
            onCheckedChange = AppSettings::setVolumeKeysControlTv,
            leadingIcon = Icons.AutoMirrored.Filled.VolumeUp
        )
        GroupDivider()
        SwitchRow(
            title = "Subtítulos en español",
            subtitle = "Si el video no está en español y la página tiene subtítulos, se mandan al TV. No todos los TVs los muestran.",
            checked = subtitles,
            onCheckedChange = AppSettings::setSubtitlesEnabled,
            leadingIcon = Icons.Default.Subtitles
        )
        GroupDivider()
        SwitchRow(
            title = "Baja latencia en vivos",
            subtitle = "Reduce al mínimo el atraso en partidos y canales en vivo arrancando en el último segmento y recargando más rápido. Si se traba en tu Wi-Fi, apagalo.",
            checked = lowLatencyLive,
            onCheckedChange = AppSettings::setLowLatencyLive,
            leadingIcon = Icons.Default.Bolt
        )
        GroupDivider()
        ClickRow(
            title = "Batería en segundo plano",
            subtitle = if (batteryUnrestricted) {
                "Sin restricciones. El envío al TV se mantiene estable con la pantalla apagada."
            } else {
                "Si el video se corta al apagar la pantalla, elegí «Sin restricciones» en la batería de Castly."
            },
            onClick = {
                if (!openBatteryOptimizationSettings(context)) {
                    onShowSnackbar("No se pudieron abrir los ajustes de batería")
                }
            },
            leadingIcon = Icons.Default.BatterySaver,
            badge = if (batteryUnrestricted) "Sin límites" else "Optimizada"
        )
    }
}

@Composable
private fun QuickAccessSection(onShowSnackbar: (String) -> Unit) {
    val context = LocalContext.current

    SettingsGroup("Accesos rápidos") {
        ClickRow(
            title = "Botón en los ajustes rápidos",
            subtitle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                "Pausá la tele deslizando desde arriba de la pantalla, sin abrir Castly."
            } else {
                "Deslizá desde arriba, tocá el lápiz y arrastrá «Pausar la tele»."
            },
            onClick = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                { addTile(context, onShowSnackbar) }
            } else {
                null
            },
            leadingIcon = Icons.Default.PauseCircle
        )
        GroupDivider()
        ClickRow(
            title = "Widget en la pantalla de inicio",
            subtitle = "Muestra qué estás viendo y te deja pausar, adelantar o detener.",
            onClick = {
                val manager = AppWidgetManager.getInstance(context)
                val asked = manager.isRequestPinAppWidgetSupported &&
                    manager.requestPinAppWidget(ComponentName(context, CastWidget::class.java), null, null)
                if (!asked) onShowSnackbar("Mantené apretada la pantalla de inicio, tocá Widgets y buscá Castly")
            },
            leadingIcon = Icons.Default.Widgets
        )
    }
}

@Composable
private fun BackupSection(onShowSnackbar: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val saveBackup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openOutputStream(uri, "wt")!!.use { Backup.save(context, it) } }
            }
            onShowSnackbar(if (saved.isSuccess) "Copia guardada" else "No se pudo guardar la copia")
        }
    }
    val openBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val restored = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openInputStream(uri)!!.use { Backup.restore(context, it) } }
            }
            onShowSnackbar(restored.fold({ "Listo: $it" }, { (it as? BackupException)?.message ?: "No se pudo leer la copia" }))
        }
    }

    SettingsGroup("Copia de seguridad") {
        ClickRow(
            title = "Guardar en un archivo",
            subtitle = "Tus sitios, el historial, lo elegido en cada serie y las listas de canales. Muestra qué viste: guardalo en un lugar tuyo.",
            onClick = {
                runCatching { saveBackup.launch("Castly ${LocalDate.now()}.zip") }
                    .onFailure { onShowSnackbar("No hay ninguna app para guardar archivos") }
            },
            leadingIcon = Icons.Default.Save
        )
        GroupDivider()
        ClickRow(
            title = "Recuperar de un archivo",
            subtitle = "Agrega lo que falte. No borra nada de lo que ya tenés.",
            onClick = {
                runCatching { openBackup.launch(arrayOf("application/zip", "application/octet-stream", "application/x-zip-compressed")) }
                    .onFailure { onShowSnackbar("No hay ninguna app para abrir archivos") }
            },
            leadingIcon = Icons.Default.Restore
        )
    }
}

@Composable
private fun BrowserSection(
    searchEngine: SearchEngine,
    adBlockPausedSitesCount: Int,
    onOpenEngineDialog: () -> Unit,
    onOpenPausedSitesDialog: () -> Unit,
    onOpenClearDialog: () -> Unit,
    onShowSnackbar: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val adBlockEnabled by AppSettings.adBlockEnabled.collectAsStateWithLifecycle()
    val adBlockStatus by AdBlockEngine.status.collectAsStateWithLifecycle()

    SettingsGroup("Navegador") {
        ClickRow(
            title = "Buscador",
            subtitle = "${searchEngine.displayName}: página de inicio y búsquedas desde la barra",
            onClick = onOpenEngineDialog,
            leadingIcon = Icons.Default.Search
        )
        GroupDivider()
        SwitchRow(
            title = "Bloquear publicidad",
            subtitle = "Saca anuncios y rastreadores de las páginas. Si un video no carga, probá apagarlo.",
            checked = adBlockEnabled,
            onCheckedChange = { enabled ->
                AppSettings.setAdBlockEnabled(enabled)
                if (enabled) AdBlockEngine.refreshIfStaleAsync(context.applicationContext)
            },
            leadingIcon = Icons.Default.Shield
        )
        if (adBlockEnabled) {
            GroupDivider()
            val listAge = adBlockStatus.listUpdatedAt?.let {
                DateUtils.getRelativeTimeSpanString(it, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
                    .toString().lowercase()
            }
            ClickRow(
                title = "Actualizar lista de bloqueo",
                subtitle = "%,d dominios bloqueados".format(Locale.forLanguageTag("es-AR"), adBlockStatus.domains) +
                    (if (listAge != null) " · lista HaGeZi Pro de $listAge" else " · todavía sin la lista completa") +
                    ". Se actualiza sola cada semana.",
                onClick = {
                    if (adBlockStatus.updating) return@ClickRow
                    val deferred = AdBlockEngine.refreshAsync(context.applicationContext)
                    scope.launch {
                        val ok = deferred.await()
                        onShowSnackbar(if (ok) "Lista actualizada" else "No se pudo bajar la lista")
                    }
                },
                leadingIcon = Icons.Default.Refresh,
                trailing = {
                    if (adBlockStatus.updating) {
                        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
                    }
                }
            )
            if (adBlockPausedSitesCount > 0) {
                GroupDivider()
                ClickRow(
                    title = "Sitios con AdBlock pausado",
                    subtitle = "$adBlockPausedSitesCount sitio(s) sin bloqueo de anuncios",
                    onClick = onOpenPausedSitesDialog,
                    leadingIcon = Icons.Default.RemoveModerator,
                    badge = adBlockPausedSitesCount.toString()
                )
            }
        }
        GroupDivider()
        ClickRow(
            title = "Borrar datos de navegación",
            subtitle = "Cookies, caché, sesiones iniciadas, historial de últimos envíos y cola guardada",
            onClick = onOpenClearDialog,
            leadingIcon = Icons.Default.DeleteOutline,
            danger = true
        )
    }
}

@Composable
private fun MostUsedSitesSection(dataCleared: Int, onOpenUrl: (String) -> Unit) {
    val usedSites = remember(dataCleared) { SiteHealth.mostUsed(MAX_SITES_SHOWN) }
    if (usedSites.isNotEmpty()) SettingsGroup("Tus sitios más usados") {
        usedSites.forEachIndexed { i, site ->
            if (i > 0) GroupDivider()
            val lastWorked = DateUtils.getRelativeTimeSpanString(site.lastWorkedMs, System.currentTimeMillis(), DateUtils.DAY_IN_MILLIS)
            ClickRow(
                title = site.host,
                subtitle = if (site.broken) "Dejó de andar: los últimos ${site.failsInARow} envíos fallaron. Último bueno: $lastWorked."
                else "Anda. Último envío bueno: $lastWorked.",
                onClick = { onOpenUrl("https://${site.host}") },
                leadingIcon = if (site.broken) Icons.Default.ErrorOutline else Icons.Default.CheckCircleOutline,
                danger = site.broken
            )
        }
    }
}

@Composable
private fun AdvancedSection(onShowSnackbar: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val diagnostics by AppSettings.diagnosticsMode.collectAsStateWithLifecycle()

    SettingsGroup("Avanzado") {
        ClickRow(
            title = "Mandar informe del último envío al TV",
            subtitle = "Si algo falló, compartí el informe de diagnóstico: incluye el detalle técnico de qué pasó con el TV y el video.",
            onClick = {
                scope.launch {
                    val report = withContext(Dispatchers.IO) { CastManager.reportText() }
                    if (report == null) {
                        onShowSnackbar("Todavía no mandaste nada al TV")
                    } else if (!shareReport(context, report)) {
                        onShowSnackbar("No hay ninguna app para compartir")
                    }
                }
            },
            leadingIcon = Icons.Default.Share
        )
        GroupDivider()
        SwitchRow(
            title = "Modo diagnóstico",
            subtitle = "Agrega al navegador un botón que muestra qué pidió la página. Sirve para ver por qué un sitio no levanta el video.",
            checked = diagnostics,
            onCheckedChange = AppSettings::setDiagnosticsMode,
            leadingIcon = Icons.Default.BugReport
        )
    }
}

@Composable
private fun AboutSection(
    onOpenUrl: (String) -> Unit,
    onOpenHelpDialog: () -> Unit,
    onOpenLicensesDialog: () -> Unit
) {
    val context = LocalContext.current
    val tour = LocalTour.current
    val scope = rememberCoroutineScope()
    val checkUpdates by AppSettings.checkUpdates.collectAsStateWithLifecycle()
    val newVersion by UpdateChecker.newVersion.collectAsStateWithLifecycle()

    SettingsGroup("Acerca de") {
        ClickRow(
            title = "Castly ${BuildConfig.VERSION_NAME}",
            subtitle = "Manda videos de páginas web al Smart TV por DLNA o Chromecast.\nCompilación ${BuildConfig.BUILD_ID}",
            onClick = null,
            leadingIcon = Icons.Default.Cast
        )
        newVersion?.let { tag ->
            GroupDivider()
            ClickRow(
                title = "Hay una versión nueva: ${tag.removePrefix("v")}",
                subtitle = "Tocá para ver la descarga en GitHub.",
                onClick = {
                    val url = UpdateChecker.releaseUrl(tag)
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) }
                        .onFailure { onOpenUrl(url) }
                },
                leadingIcon = Icons.Default.SystemUpdate
            )
        }
        GroupDivider()
        SwitchRow(
            title = "Avisar versiones nuevas",
            subtitle = "Una vez por día consulta en GitHub cuál es la última versión, sin mandar datos tuyos.",
            checked = checkUpdates,
            onCheckedChange = { enabled ->
                AppSettings.setCheckUpdates(enabled)
                scope.launch(Dispatchers.IO) { UpdateChecker.check() }
            },
            leadingIcon = Icons.Default.SystemUpdate
        )
        GroupDivider()
        ClickRow(
            title = "Ver la visita guiada",
            subtitle = "Te señala en la app qué tocar para mandar un video",
            onClick = tour::start,
            leadingIcon = Icons.Default.TouchApp
        )
        GroupDivider()
        ClickRow(
            title = "Ayuda",
            subtitle = "Cómo mandar un video y qué hacer si el TV no aparece",
            onClick = onOpenHelpDialog,
            leadingIcon = Icons.AutoMirrored.Filled.HelpOutline
        )
        GroupDivider()
        ClickRow(
            title = "Licencias",
            subtitle = "Software de código abierto y licencia de la app",
            onClick = onOpenLicensesDialog,
            leadingIcon = Icons.Default.Description
        )
        GroupDivider()
        ClickRow(
            title = "Política de privacidad",
            subtitle = "Ver cómo se manejan tus datos",
            onClick = { onOpenUrl("https://github.com/TizianoBertinetti/castly/blob/main/POLITICA_DE_PRIVACIDAD.md") },
            leadingIcon = Icons.Default.PrivacyTip
        )
    }
}

@Composable
private fun rememberBatteryUnrestricted(context: Context): Boolean {
    val lifecycleOwner = LocalLifecycleOwner.current
    var batteryUnrestricted by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryUnrestricted = isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    return batteryUnrestricted
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
    return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
}

private fun openBatteryOptimizationSettings(context: Context): Boolean {
    val appDetailsIntent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null)
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (runCatching { context.startActivity(appDetailsIntent) }.isSuccess) return true

    val batteryListIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return runCatching { context.startActivity(batteryListIntent) }.isSuccess
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun addTile(context: Context, onShowSnackbar: (String) -> Unit) {
    context.getSystemService(StatusBarManager::class.java).requestAddTileService(
        ComponentName(context, CastTileService::class.java),
        context.getString(R.string.tile_label),
        android.graphics.drawable.Icon.createWithResource(context, R.drawable.ic_stat_castly),
        context.mainExecutor
    ) { result ->
        when (result) {
            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> onShowSnackbar("Botón agregado")
            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> onShowSnackbar("El botón ya está en los ajustes rápidos")
        }
    }
}

private const val MAX_SITES_SHOWN = 6
