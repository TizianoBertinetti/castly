package com.personal.castly.ui.cast

import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.personal.castly.core.stream.LocalMediaReader
import com.personal.castly.core.subtitles.FoundSubtitle
import com.personal.castly.core.subtitles.OpenSubtitles
import com.personal.castly.core.subtitles.SubtitleQuery
import com.personal.castly.data.settings.AppSettings
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val SPANISH = listOf("ea", "es")
private val ENGLISH = listOf("en")

/** Busca subtítulos en OpenSubtitles.com y devuelve el archivo elegido, ya guardado en el celular. */
@Composable
fun SubtitleSearchDialog(videoTitle: String, onPicked: (uri: String, label: String) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val links = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val service = remember { OpenSubtitles(userToken = AppSettings::subtitleAccountToken) }

    var text by rememberSaveable { mutableStateOf(SubtitleQuery.from(videoTitle).text) }
    var languages by remember { mutableStateOf(SPANISH) }
    var results by remember { mutableStateOf<List<FoundSubtitle>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var signingIn by remember { mutableStateOf(false) }
    var search by remember { mutableIntStateOf(1) }

    var job by remember { mutableStateOf<Job?>(null) }

    fun run(replace: Boolean = false, action: suspend () -> Unit) {
        if (busy && !replace) return
        job?.cancel()
        busy = true
        problem = null
        job = scope.launch {
            val mine = coroutineContext[Job]
            try {
                action()
            } catch (e: OpenSubtitles.QuotaException) {
                problem = e.message
                if (e.canSignIn) {
                    // Una sesión vencida tampoco deja usar las descargas sin cuenta
                    if (!signingIn) AppSettings.setSubtitleAccountToken(null)
                    signingIn = true
                }
            } catch (e: IOException) {
                problem = e.message?.takeIf { "OpenSubtitles" in it || "Demasiados" in it || "contraseña" in it || "subtítulo" in it }
                    ?: "No se pudo conectar con OpenSubtitles. Fijate que haya internet."
            } finally {
                // Una búsqueda reemplazada no apaga el aviso de la que la reemplazó
                if (job === mine) busy = false
            }
        }
    }

    LaunchedEffect(search, languages) {
        if (text.isBlank()) return@LaunchedEffect
        // Cambiar de idioma a mitad de una búsqueda la reemplaza
        run(replace = true) { results = withContext(Dispatchers.IO) { service.search(SubtitleQuery.from(text), languages) } }
    }

    fun pick(found: FoundSubtitle) = run {
        val file = withContext(Dispatchers.IO) {
            val folder = LocalMediaReader.subtitleFolder(context)
            // Lo ya bajado se usa de nuevo sin gastar otra descarga
            File(folder, "${found.fileId}.srt").takeIf { it.isFile } ?: OpenSubtitles.store(folder, found.fileId, service.download(found.fileId))
        }
        onPicked(Uri.fromFile(file).toString(), found.release)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        title = { Text(if (signingIn) "Tu cuenta de OpenSubtitles" else "Buscar subtítulos") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                problem?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
                if (signingIn) {
                    SignInForm(busy) { user, password ->
                        run {
                            AppSettings.setSubtitleAccountToken(withContext(Dispatchers.IO) { service.signIn(user, password) })
                            signingIn = false
                        }
                    }
                } else {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        label = { Text("Película, o serie y capítulo") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { search++ }),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        FilterChip(languages == SPANISH, { languages = SPANISH }, { Text("Español") })
                        FilterChip(languages == ENGLISH, { languages = ENGLISH }, { Text("Inglés") })
                        if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    }
                    val found = results
                    if (found != null && found.isEmpty() && !busy) {
                        Text("No hay resultados. Probá con el título original.", style = MaterialTheme.typography.bodyMedium)
                    }
                    LazyColumn(Modifier.heightIn(max = 280.dp)) {
                        items(found.orEmpty(), key = { it.fileId }) { item ->
                            Column(
                                Modifier.fillMaxWidth().clickable(enabled = !busy) { pick(item) }.padding(vertical = 10.dp)
                            ) {
                                Text(item.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    item.release + if (item.automatic) " · traducción automática" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis
                                )
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                }
                Text(
                    "Subtítulos de OpenSubtitles.com",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable { links.openUri("https://opensubtitles.com") }.padding(vertical = 4.dp)
                )
            }
        },
        confirmButton = {
            if (!signingIn) Button(onClick = { search++ }, enabled = !busy && text.isNotBlank()) { Text("Buscar") }
        },
        dismissButton = {
            TextButton(onClick = { if (signingIn) signingIn = false else onDismiss() }) { Text(if (signingIn) "Volver" else "Cerrar") }
        }
    )
}

@Composable
private fun SignInForm(busy: Boolean, onSignIn: (String, String) -> Unit) {
    // La contraseña vive solo mientras el formulario está abierto
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    Text(
        "Con una cuenta gratis de OpenSubtitles.com hay más descargas por día. Castly no guarda la contraseña.",
        style = MaterialTheme.typography.bodyMedium
    )
    OutlinedTextField(user, { user = it }, label = { Text("Usuario") }, singleLine = true, keyboardOptions = KeyboardOptions(autoCorrectEnabled = false), modifier = Modifier.fillMaxWidth())
    OutlinedTextField(
        password, { password = it }, label = { Text("Contraseña") }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth()
    )
    Button(onClick = { onSignIn(user.trim(), password) }, enabled = !busy && user.isNotBlank() && password.isNotEmpty()) { Text("Entrar") }
}
