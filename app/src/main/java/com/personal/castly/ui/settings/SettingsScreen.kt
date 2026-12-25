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
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.BatterySaver
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CheckCircleOutline
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FormatSize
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
import androidx.compose.material.icons.filled.VpnLock
import androidx.compose.material.icons.filled.Widgets
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.personal.castly.BuildConfig
import com.personal.castly.R
import com.personal.castly.cast.CastManager
import com.personal.castly.core.adblocker.AdBlockEngine
import com.personal.castly.core.stream.LocalMediaReader
import com.personal.castly.core.update.UpdateChecker
import com.personal.castly.data.backup.Backup
import com.personal.castly.data.backup.BackupException
import com.personal.castly.data.history.CastHistory
import com.personal.castly.data.history.CastQueue
import com.personal.castly.data.history.SeriesChoices
import com.personal.castly.data.history.SiteHealth
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.data.settings.AppTheme
import com.personal.castly.data.settings.SearchEngine
import com.personal.castly.data.settings.UiScale
import com.personal.castly.ui.cast.shareReport
import com.personal.castly.ui.components.BalancedColumns
import com.personal.castly.ui.components.MAX_CONTENT_WIDTH
import com.personal.castly.ui.quick.CastTileService
import com.personal.castly.ui.quick.CastWidget
import com.personal.castly.ui.theme.Castly
import com.personal.castly.ui.theme.ColonBlack
import com.personal.castly.ui.theme.ColonRed
import com.personal.castly.ui.theme.DarkPalette
import com.personal.castly.ui.theme.LightPalette
import com.personal.castly.ui.theme.SurfaceVariantDark
import com.personal.castly.ui.tour.LocalTour
import java.io.IOException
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
    val tour = LocalTour.current
    val openBrowserOnStart by AppSettings.openBrowserOnStart.collectAsStateWithLifecycle()
    val searchEngine by AppSettings.searchEngine.collectAsStateWithLifecycle()
    val adBlockEnabled by AppSettings.adBlockEnabled.collectAsStateWithLifecycle()
    val adBlockPausedSites by AppSettings.adBlockPausedSites.collectAsStateWithLifecycle()
    val adBlockStatus by AdBlockEngine.status.collectAsStateWithLifecycle()
    val diagnostics by AppSettings.diagnosticsMode.collectAsStateWithLifecycle()
    val appTheme by AppSettings.appTheme.collectAsStateWithLifecycle()
    val uiScale by AppSettings.uiScale.collectAsStateWithLifecycle()
    val castToLastTv by AppSettings.castToLastTv.collectAsStateWithLifecycle()
    val volumeKeysControlTv by AppSettings.volumeKeysControlTv.collectAsStateWithLifecycle()
    val autoNextEpisode by AppSettings.autoNextEpisode.collectAsStateWithLifecycle()
    val subtitles by AppSettings.subtitlesEnabled.collectAsStateWithLifecycle()
    val lowLatencyLive by AppSettings.lowLatencyLive.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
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

    val checkUpdates by AppSettings.checkUpdates.collectAsStateWithLifecycle()
    val newVersion by UpdateChecker.newVersion.collectAsStateWithLifecycle()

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

    var showEngineDialog by remember { mutableStateOf(false) }
    var licenseTexts by remember { mutableStateOf<String?>(null) }
    var showClearDialog by remember { mutableStateOf(false) }
    var showHelpDialog by remember { mutableStateOf(false) }
    var showLicensesDialog by remember { mutableStateOf(false) }
    var showPausedSitesDialog by remember { mutableStateOf(false) }
    var dataCleared by remember { mutableIntStateOf(0) }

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

        SettingsGroup("Al abrir la app") {
            SwitchRow(
                title = "Abrir directo en el navegador",
                subtitle = "Saltea el inicio y arranca en la página de ${searchEngine.displayName}.",
                checked = openBrowserOnStart,
                onCheckedChange = AppSettings::setOpenBrowserOnStart,
                leadingIcon = Icons.Default.OpenInBrowser
            )
        }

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

        SettingsGroup("Navegador") {
            ClickRow(
                title = "Buscador",
                subtitle = "${searchEngine.displayName}: página de inicio y búsquedas desde la barra",
                onClick = { showEngineDialog = true },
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
                if (adBlockPausedSites.isNotEmpty()) {
                    GroupDivider()
                    ClickRow(
                        title = "Sitios con AdBlock pausado",
                        subtitle = "${adBlockPausedSites.size} sitio(s) sin bloqueo de anuncios",
                        onClick = { showPausedSitesDialog = true },
                        leadingIcon = Icons.Default.RemoveModerator,
                        badge = adBlockPausedSites.size.toString()
                    )
                }
            }
            GroupDivider()
            ClickRow(
                title = "Borrar datos de navegación",
                subtitle = "Cookies, caché, sesiones iniciadas, historial de últimos envíos y cola guardada",
                onClick = { showClearDialog = true },
                leadingIcon = Icons.Default.DeleteOutline,
                danger = true
            )
        }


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
                onClick = { showHelpDialog = true },
                leadingIcon = Icons.AutoMirrored.Filled.HelpOutline
            )
            GroupDivider()
            ClickRow(
                title = "Licencias",
                subtitle = "Software de código abierto y licencia de la app",
                onClick = { showLicensesDialog = true },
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

    if (showEngineDialog) {
        AlertDialog(
            onDismissRequest = { showEngineDialog = false },
            title = { Text("Buscador") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    SearchEngine.entries.forEach { engine ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp)
                                .selectable(
                                    selected = engine == searchEngine,
                                    role = Role.RadioButton,
                                    onClick = {
                                        AppSettings.setSearchEngine(engine)
                                        showEngineDialog = false
                                    }
                                )
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = engine == searchEngine,
                                onClick = null,
                                colors = RadioButtonDefaults.colors(selectedColor = MaterialTheme.colorScheme.primary)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(engine.displayName)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showEngineDialog = false }) { Text("Cerrar", color = MaterialTheme.colorScheme.onSurface) }
            }
        )
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text("Borrar datos de navegación") },
            text = { Text("Se cierran las sesiones iniciadas en las páginas y se borran cookies, caché, el historial de últimos envíos, lo elegido en cada serie, cómo anduvo cada sitio, los subtítulos bajados, el informe del último envío y la cola de reproducción. Tus sitios guardados no se tocan.") },
            confirmButton = {
                Button(onClick = {
                    clearBrowsingData(context)
                    dataCleared++
                    showClearDialog = false
                    onShowSnackbar("Datos de navegación borrados")
                }) { Text("Borrar") }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) { Text("Cancelar", color = MaterialTheme.colorScheme.onSurface) }
            }
        )
    }

    if (showHelpDialog) {
        AlertDialog(
            onDismissRequest = { showHelpDialog = false },
            title = { Text("Ayuda") },
            text = {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("Cómo mandar un video", style = MaterialTheme.typography.titleMedium, color = Castly.colors.accentText)
                    Text(
                        "Buscá o pegá la dirección de una página con video en Inicio o en el navegador. Al reproducirlo, tocá 'Enviar al TV' y elegí tu TV.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text("Qué hacer si el TV no aparece", style = MaterialTheme.typography.titleMedium, color = Castly.colors.accentText)
                    Text(
                        "1. Verificá que el celular y el TV estén en la misma red Wi-Fi (no uses datos móviles ni redes de invitados).\n2. Asegurate de que el TV esté prendido y conectado a la red.\n3. En el TV, revisá que la opción de DLNA, DMR o 'Reproducción remota' esté habilitada.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            },
            confirmButton = {
                Button(onClick = { showHelpDialog = false }) { Text("Entendido") }
            }
        )
    }

    if (showLicensesDialog) {
        AlertDialog(
            onDismissRequest = { showLicensesDialog = false },
            title = { Text("Licencias de código abierto") },
            text = {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("Castly", style = MaterialTheme.typography.titleMedium, color = Castly.colors.accentText)
                    Text(
                        "Licencia MIT\nCopyright (c) 2026 Tiziano Bertinetti\n\nPermission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the \"Software\"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:\n\nThe above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.\n\nTHE SOFTWARE IS PROVIDED \"AS IS\", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    TextButton(onClick = {
                        showLicensesDialog = false
                        scope.launch { licenseTexts = withContext(Dispatchers.IO) { readLicenseTexts(context) } }
                    }) { Text("Ver textos completos", color = Castly.colors.accentText) }
                    Text("Bibliotecas utilizadas", style = MaterialTheme.typography.titleMedium, color = Castly.colors.accentText)
                    Text(
                        "• AndroidX (Core, Activity, WebKit, Room) — Apache License 2.0\n" +
                        "• Jetpack Compose (UI, Material 3, Icons, Navigation, Lifecycle) — Apache License 2.0\n" +
                        "• AndroidX Media3 (ExoPlayer) y Guava — Apache License 2.0\n" +
                        "• ZXing Core (códigos QR) — Apache License 2.0\n" +
                        "• mpegts.js (receptor web) — Apache License 2.0\n" +
                        "• Kotlin, KotlinX Coroutines y Serialization — Apache License 2.0\n" +
                        "• OkHttp y Okio (Square, Inc.) — Apache License 2.0\n" +
                        "• es6-promise, events y webworkify-webpack (dentro de mpegts.js) — MIT\n" +
                        "• Lista de sufijos públicos (dentro de OkHttp) — Mozilla Public License 2.0",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            },
            confirmButton = {
                Button(onClick = { showLicensesDialog = false }) { Text("Cerrar") }
            }
        )
    }

    licenseTexts?.let { texts ->
        AlertDialog(
            onDismissRequest = { licenseTexts = null },
            title = { Text("Textos de licencia") },
            text = {
                // Por párrafos: el texto completo en un solo Text se mide entero de una
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(texts.split("\n\n")) { paragraph ->
                        Text(paragraph, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            },
            confirmButton = {
                Button(onClick = { licenseTexts = null }) { Text("Cerrar") }
            }
        )
    }

    if (showPausedSitesDialog) {
        LaunchedEffect(adBlockPausedSites.isEmpty()) {
            if (adBlockPausedSites.isEmpty()) showPausedSitesDialog = false
        }
        AlertDialog(
            onDismissRequest = { showPausedSitesDialog = false },
            title = { Text("Sitios con AdBlock pausado") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    adBlockPausedSites.sorted().forEach { host ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = host,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(onClick = { AppSettings.removeAdBlockPausedSite(host) }) {
                                Icon(Icons.Default.Close, contentDescription = "Reactivar AdBlock en $host")
                            }
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    AppSettings.clearAdBlockPausedSites()
                    showPausedSitesDialog = false
                }) { Text("Reactivar todos", color = Castly.colors.accentText) }
            },
            confirmButton = {
                Button(onClick = { showPausedSitesDialog = false }) { Text("Cerrar") }
            }
        )
    }
}

@Composable
private fun ThemeCardsSelector(
    selected: AppTheme,
    onSelect: (AppTheme) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val systemDark = isSystemInDarkTheme()
    val systemColors = remember(systemDark) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val dynamic = if (systemDark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            Triple(dynamic.background, dynamic.surfaceContainerHigh, dynamic.primary)
        } else {
            val base = if (systemDark) DarkPalette else LightPalette
            Triple(base.paper, base.panelHead, base.accent)
        }
    }

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        AppTheme.choices.forEach { option ->
            val isSelected = option == selected
            val (bg, card, accent) = when (option) {
                AppTheme.COLON -> Triple(ColonBlack, SurfaceVariantDark, ColonRed)
                AppTheme.LIGHT -> Triple(LightPalette.paper, LightPalette.panel, LightPalette.accent)
                AppTheme.DARK -> Triple(DarkPalette.paper, DarkPalette.panelHead, DarkPalette.accent)
                AppTheme.SYSTEM -> systemColors
            }
            val shortName = option.displayName.substringBefore(' ')
            Surface(
                onClick = { onSelect(option) },
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(
                    width = if (isSelected) 2.dp else 1.dp,
                    color = if (isSelected) MaterialTheme.colorScheme.primary else Castly.colors.divider
                ),
                modifier = Modifier.weight(1f)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(38.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(bg)
                            .padding(5.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxSize()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(0.72f)
                                    .height(5.dp)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(accent)
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(14.dp)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(card)
                            )
                        }
                    }
                    Text(
                        text = shortName,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun UiScaleSelector(
    selected: UiScale,
    onSelect: (UiScale) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Default.FormatSize,
                contentDescription = null,
                tint = Castly.colors.accentText,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(14.dp))
            RowTexts(
                title = "Tamaño de la interfaz",
                subtitle = "Ajusta texto, botones e íconos en toda la app",
                danger = false,
                modifier = Modifier.weight(1f)
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            UiScale.entries.forEach { option ->
                val isSelected = option == selected
                Surface(
                    selected = isSelected,
                    onClick = { onSelect(option) },
                    shape = RoundedCornerShape(14.dp),
                    color = if (isSelected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = BorderStroke(
                        width = if (isSelected) 2.dp else 1.dp,
                        color = if (isSelected) MaterialTheme.colorScheme.primary else Castly.colors.divider
                    ),
                    modifier = Modifier.weight(1f)
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Box(
                            modifier = Modifier.defaultMinSize(minHeight = 30.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "Aa",
                                fontSize = when (option) {
                                    UiScale.SMALL -> 14.sp
                                    UiScale.MEDIUM -> 18.sp
                                    UiScale.LARGE -> 22.sp
                                },
                                fontWeight = FontWeight.Bold,
                                color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Text(
                            text = option.displayName,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun SettingsGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = Castly.colors.accentText,
            modifier = Modifier.padding(start = 20.dp, top = 18.dp, bottom = 8.dp)
        )
        Column(
            modifier = Modifier
                .padding(horizontal = 16.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surfaceContainer),
            content = content
        )
    }
}

@Composable
internal fun GroupDivider() = HorizontalDivider(color = Castly.colors.divider, modifier = Modifier.padding(start = 16.dp))

@Composable
internal fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    leadingIcon: ImageVector? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Switch) { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (leadingIcon != null) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = Castly.colors.accentText,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(14.dp))
        }
        RowTexts(title, subtitle, danger = false, modifier = Modifier.weight(1f))
        Spacer(modifier = Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                checkedTrackColor = MaterialTheme.colorScheme.primary,
                uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                uncheckedTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                uncheckedBorderColor = MaterialTheme.colorScheme.outline
            )
        )
    }
}

@Composable
internal fun ClickRow(
    title: String,
    subtitle: String,
    onClick: (() -> Unit)?,
    leadingIcon: ImageVector? = null,
    danger: Boolean = false,
    badge: String? = null,
    trailing: @Composable () -> Unit = {}
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (leadingIcon != null) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = if (danger) MaterialTheme.colorScheme.error else Castly.colors.accentText,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(14.dp))
        }
        RowTexts(title, subtitle, danger = danger, modifier = Modifier.weight(1f))
        if (badge != null) {
            Spacer(modifier = Modifier.width(8.dp))
            Surface(
                shape = RoundedCornerShape(99.dp),
                color = MaterialTheme.colorScheme.secondaryContainer
            ) {
                Text(
                    text = badge,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }
        }
        trailing()
    }
}

@Composable
private fun RowTexts(title: String, subtitle: String, danger: Boolean = false, modifier: Modifier) {
    Column(modifier = modifier) {
        Text(
            title,
            style = MaterialTheme.typography.bodyLarge,
            color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
        )
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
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

private fun readLicenseTexts(context: Context): String = runCatching {
    val dir = "licencias"
    context.assets.list(dir).orEmpty().sorted().joinToString("\n\n") { name ->
        val body = context.assets.open("$dir/$name").bufferedReader().use { it.readText() }
        "──── ${name.removeSuffix(".txt")} ────\n\n${body.replace("\r\n", "\n").trim()}"
    }
}.getOrDefault("").ifEmpty { "No se pudieron leer los textos. Están en el repositorio del proyecto." }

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

/** Cookies, almacenamiento de las páginas (localStorage, IndexedDB), caché HTTP del WebView, historial, cola e informe de envíos. */
private fun clearBrowsingData(context: Context) {
    CastHistory.clear()
    AppSettings.clearEpisodeSites()
    CastQueue.clear()
    SeriesChoices.clear()
    SiteHealth.clear()
    AppSettings.setSubtitleAccountToken(null)
    LocalMediaReader.subtitleFolder(context).listFiles()?.forEach { it.delete() }
    CastManager.clearReport()
    CookieManager.getInstance().apply {
        removeAllCookies(null)
        flush()
    }
    WebStorage.getInstance().deleteAllData()
    // La caché del WebView es compartida por la app: alcanza con limpiarla desde cualquier instancia
    WebView(context).apply {
        clearCache(true)
        destroy()
    }
}

private const val MAX_SITES_SHOWN = 6
