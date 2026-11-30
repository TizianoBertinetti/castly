package com.personal.castly.ui.settings

import android.content.Context
import android.text.format.DateUtils
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.compose.runtime.rememberCoroutineScope
import com.personal.castly.BuildConfig
import com.personal.castly.cast.CastManager
import com.personal.castly.core.adblocker.AdBlockEngine
import com.personal.castly.data.history.CastHistory
import com.personal.castly.ui.cast.shareReport
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.data.settings.AppTheme
import com.personal.castly.data.settings.SearchEngine
import com.personal.castly.ui.theme.BrandTitle
import com.personal.castly.ui.theme.Castly

@Composable
fun SettingsScreen(
    onOpenUrl: (String) -> Unit,
    onShowSnackbar: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val openBrowserOnStart by AppSettings.openBrowserOnStart.collectAsStateWithLifecycle()
    val searchEngine by AppSettings.searchEngine.collectAsStateWithLifecycle()
    val adBlockEnabled by AppSettings.adBlockEnabled.collectAsStateWithLifecycle()
    val adBlockStatus by AdBlockEngine.status.collectAsStateWithLifecycle()
    val diagnostics by AppSettings.diagnosticsMode.collectAsStateWithLifecycle()
    val appTheme by AppSettings.appTheme.collectAsStateWithLifecycle()
    val castToLastTv by AppSettings.castToLastTv.collectAsStateWithLifecycle()
    val subtitles by AppSettings.subtitlesEnabled.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    var showThemeDialog by remember { mutableStateOf(false) }
    var showEngineDialog by remember { mutableStateOf(false) }
    var showClearDialog by remember { mutableStateOf(false) }
    var showHelpDialog by remember { mutableStateOf(false) }
    var showLicensesDialog by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 24.dp)
    ) {
        Column(modifier = Modifier.padding(start = 18.dp, top = 12.dp, bottom = 8.dp)) {
            Text("AJUSTES", style = BrandTitle, color = MaterialTheme.colorScheme.onSurface)
            Box(modifier = Modifier.padding(top = 2.dp).width(32.dp).height(2.dp).background(MaterialTheme.colorScheme.primary))
        }

        SettingsGroup("Apariencia") {
            ClickRow(
                title = "Tema",
                subtitle = appTheme.displayName,
                onClick = { showThemeDialog = true }
            )
        }

        SettingsGroup("Al abrir la app") {
            SwitchRow(
                title = "Abrir directo en el navegador",
                subtitle = "Saltea el inicio y arranca en la página de ${searchEngine.displayName}.",
                checked = openBrowserOnStart,
                onCheckedChange = AppSettings::setOpenBrowserOnStart
            )
        }

        SettingsGroup("Envío al TV") {
            SwitchRow(
                title = "Mandar directo a la última TV",
                subtitle = "Si la última tele que usaste está prendida, el botón de enviar la usa sin preguntar. Para cambiarla, tocá \"Cambiar TV\" en el aviso.",
                checked = castToLastTv,
                onCheckedChange = AppSettings::setCastToLastTv
            )
            GroupDivider()
            SwitchRow(
                title = "Subtítulos en español",
                subtitle = "Si el video no está en español y la página tiene subtítulos, se mandan al TV. No todas las teles los muestran.",
                checked = subtitles,
                onCheckedChange = AppSettings::setSubtitlesEnabled
            )
        }

        SettingsGroup("Navegador") {
            ClickRow(
                title = "Buscador",
                subtitle = "${searchEngine.displayName}: página de inicio y búsquedas desde la barra",
                onClick = { showEngineDialog = true }
            )
            GroupDivider()
            SwitchRow(
                title = "Bloquear publicidad",
                subtitle = "Saca anuncios y rastreadores de las páginas. Si un video no carga, probá apagarlo.",
                checked = adBlockEnabled,
                onCheckedChange = AppSettings::setAdBlockEnabled
            )
            if (adBlockEnabled) {
                GroupDivider()
                val listAge = adBlockStatus.listUpdatedAt?.let {
                    DateUtils.getRelativeTimeSpanString(it, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
                        .toString().lowercase()
                }
                ClickRow(
                    title = "Actualizar lista de bloqueo",
                    subtitle = "%,d dominios bloqueados".format(Locale("es", "AR"), adBlockStatus.domains) +
                        (if (listAge != null) " · lista HaGeZi Pro de $listAge" else " · todavía sin la lista completa") +
                        ". Se actualiza sola cada semana.",
                    onClick = {
                        scope.launch {
                            val ok = AdBlockEngine.refresh(context.applicationContext)
                            onShowSnackbar(if (ok) "Lista actualizada" else "No se pudo bajar la lista")
                        }
                    },
                    trailing = {
                        if (adBlockStatus.updating) {
                            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
                        }
                    }
                )
            }
            GroupDivider()
            ClickRow(
                title = "Borrar datos de navegación",
                subtitle = "Cookies, caché y sesiones iniciadas en las páginas",
                onClick = { showClearDialog = true }
            )
        }

        SettingsGroup("Avanzado") {
            ClickRow(
                title = "Mandar informe del último envío al TV",
                subtitle = "Si algo no anduvo bien, mandáselo a quien te ayuda con la app: dice qué pasó con el TV y con el video.",
                onClick = {
                    scope.launch {
                        val report = withContext(Dispatchers.IO) { CastManager.reportText() }
                        if (report == null) {
                            onShowSnackbar("Todavía no mandaste nada al TV")
                        } else {
                            shareReport(context, report)
                        }
                    }
                }
            )
            GroupDivider()
            SwitchRow(
                title = "Modo diagnóstico",
                subtitle = "Agrega al navegador un botón que muestra qué pidió la página. Sirve para ver por qué un sitio no levanta el video.",
                checked = diagnostics,
                onCheckedChange = AppSettings::setDiagnosticsMode
            )
        }

        SettingsGroup("Acerca de") {
            ClickRow(
                title = "Castly ${appVersion(context)}",
                subtitle = "Manda videos de páginas web al Smart TV por DLNA.\nVersión ${BuildConfig.BUILD_ID}",
                onClick = null
            )
            GroupDivider()
            ClickRow(
                title = "Ayuda",
                subtitle = "Cómo mandar un video y qué hacer si la tele no aparece",
                onClick = { showHelpDialog = true }
            )
            GroupDivider()
            ClickRow(
                title = "Licencias",
                subtitle = "Software de código abierto y licencia de la app",
                onClick = { showLicensesDialog = true }
            )
            GroupDivider()
            ClickRow(
                title = "Política de privacidad",
                subtitle = "Ver cómo se manejan tus datos",
                onClick = { onOpenUrl("https://github.com/TizianoBertinetti/castly/blob/main/POLITICA_DE_PRIVACIDAD.md") }
            )
        }
    }

    if (showThemeDialog) {
        AlertDialog(
            onDismissRequest = { showThemeDialog = false },
            title = { Text("Tema") },
            text = {
                Column {
                    AppTheme.choices.forEach { option ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectable(
                                    selected = option == appTheme,
                                    role = Role.RadioButton,
                                    onClick = {
                                        AppSettings.setAppTheme(option)
                                        showThemeDialog = false
                                    }
                                )
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = option == appTheme,
                                onClick = null,
                                colors = RadioButtonDefaults.colors(selectedColor = MaterialTheme.colorScheme.primary)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(option.displayName)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showThemeDialog = false }) { Text("Cerrar", color = MaterialTheme.colorScheme.onSurface) }
            }
        )
    }

    if (showEngineDialog) {
        AlertDialog(
            onDismissRequest = { showEngineDialog = false },
            title = { Text("Buscador") },
            text = {
                Column {
                    SearchEngine.entries.forEach { engine ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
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
            text = { Text("Se cierran las sesiones iniciadas en las páginas y se borran cookies y caché. Tus sitios guardados no se tocan.") },
            confirmButton = {
                Button(onClick = {
                    clearBrowsingData(context)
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
                    Text("Cómo mandar un video", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    Text(
                        "Buscá o pegá la dirección de una página con video en Inicio o en el navegador. Al reproducirlo, tocá 'Enviar al TV' y elegí tu tele.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text("Qué hacer si la TV no aparece", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    Text(
                        "1. Verificá que el celular y la tele estén en la misma red Wi-Fi (no uses datos móviles ni redes de invitados).\n2. Asegurate de que la tele esté prendida y conectada a la red.\n3. En la tele, revisá que la opción de DLNA, DMR o 'Reproducción remota' esté habilitada.",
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
                    Text("Castly", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    Text(
                        "Licencia MIT\nCopyright (c) 2026 Tiziano Bertinetti\n\nPermission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the \"Software\"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:\n\nThe above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.\n\nTHE SOFTWARE IS PROVIDED \"AS IS\", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text("Bibliotecas utilizadas", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    Text(
                        "• AndroidX (Core, Activity, WebKit, Room) — Apache License 2.0\n" +
                        "• Jetpack Compose (UI, Material 3, Icons, Navigation, Lifecycle) — Apache License 2.0\n" +
                        "• KotlinX Coroutines — Apache License 2.0\n" +
                        "• OkHttp (Square, Inc.) — Apache License 2.0",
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
}

@Composable
internal fun SettingsGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Text(
        title.uppercase(),
        style = MaterialTheme.typography.labelMedium,
        color = Castly.colors.accentText,
        modifier = Modifier.padding(start = 20.dp, top = 20.dp, bottom = 8.dp)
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

@Composable
internal fun GroupDivider() = HorizontalDivider(color = Castly.colors.divider, modifier = Modifier.padding(start = 16.dp))

@Composable
internal fun SwitchRow(title: String, subtitle: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Switch) { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RowTexts(title, subtitle, Modifier.weight(1f))
        Spacer(modifier = Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                checkedTrackColor = MaterialTheme.colorScheme.primary,
                uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                uncheckedTrackColor = Castly.colors.divider
            )
        )
    }
}

@Composable
internal fun ClickRow(
    title: String,
    subtitle: String,
    onClick: (() -> Unit)?,
    trailing: @Composable () -> Unit = {}
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RowTexts(title, subtitle, Modifier.weight(1f))
        trailing()
    }
}

@Composable
private fun RowTexts(title: String, subtitle: String, modifier: Modifier) {
    Column(modifier = modifier) {
        Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun appVersion(context: Context): String =
    runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: ""

/** Cookies, almacenamiento de las páginas (localStorage, IndexedDB), caché HTTP del WebView e historial de envíos. */
private fun clearBrowsingData(context: Context) {
    CastHistory.clear()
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
