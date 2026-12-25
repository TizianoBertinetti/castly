package com.personal.castly.ui.settings

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.personal.castly.cast.CastManager
import com.personal.castly.core.stream.LocalMediaReader
import com.personal.castly.data.history.CastHistory
import com.personal.castly.data.history.CastQueue
import com.personal.castly.data.history.SeriesChoices
import com.personal.castly.data.history.SiteHealth
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.data.settings.SearchEngine
import com.personal.castly.ui.theme.Castly

@Composable
internal fun SearchEngineDialog(
    selected: SearchEngine,
    onSelect: (SearchEngine) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Buscador") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                SearchEngine.entries.forEach { engine ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .selectable(
                                selected = engine == selected,
                                role = Role.RadioButton,
                                onClick = { onSelect(engine) }
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = engine == selected,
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
            TextButton(onClick = onDismiss) { Text("Cerrar", color = MaterialTheme.colorScheme.onSurface) }
        }
    )
}

@Composable
internal fun ClearBrowsingDataDialog(
    onCleared: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Borrar datos de navegación") },
        text = { Text("Se cierran las sesiones iniciadas en las páginas y se borran cookies, caché, el historial de últimos envíos, lo elegido en cada serie, cómo anduvo cada sitio, los subtítulos bajados, el informe del último envío y la cola de reproducción. Tus sitios guardados no se tocan.") },
        confirmButton = {
            Button(onClick = {
                clearBrowsingData(context)
                onCleared()
            }) { Text("Borrar") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar", color = MaterialTheme.colorScheme.onSurface) }
        }
    )
}

@Composable
internal fun HelpDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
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
            Button(onClick = onDismiss) { Text("Entendido") }
        }
    )
}

@Composable
internal fun LicensesDialog(
    onShowFullTexts: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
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
                TextButton(onClick = onShowFullTexts) { Text("Ver textos completos", color = Castly.colors.accentText) }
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
            Button(onClick = onDismiss) { Text("Cerrar") }
        }
    )
}

@Composable
internal fun LicenseTextsDialog(
    texts: String,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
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
            Button(onClick = onDismiss) { Text("Cerrar") }
        }
    )
}

@Composable
internal fun PausedSitesDialog(
    pausedSites: Set<String>,
    onDismiss: () -> Unit
) {
    LaunchedEffect(pausedSites.isEmpty()) {
        if (pausedSites.isEmpty()) onDismiss()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Sitios con AdBlock pausado") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                pausedSites.sorted().forEach { host ->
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
                onDismiss()
            }) { Text("Reactivar todos", color = Castly.colors.accentText) }
        },
        confirmButton = {
            Button(onClick = onDismiss) { Text("Cerrar") }
        }
    )
}

internal fun readLicenseTexts(context: Context): String = runCatching {
    val dir = "licencias"
    context.assets.list(dir).orEmpty().sorted().joinToString("\n\n") { name ->
        val body = context.assets.open("$dir/$name").bufferedReader().use { it.readText() }
        "──── ${name.removeSuffix(".txt")} ────\n\n${body.replace("\r\n", "\n").trim()}"
    }
}.getOrDefault("").ifEmpty { "No se pudieron leer los textos. Están en el repositorio del proyecto." }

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
