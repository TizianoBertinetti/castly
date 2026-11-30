package com.personal.castly.ui.browser

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.personal.castly.core.sniffer.RequestLog
import com.personal.castly.ui.theme.BrandTitle
import kotlinx.coroutines.delay

/** Modo diagnóstico: qué pidió la página, para entender por qué un sitio no levanta el video. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RequestLogSheet(pageUrl: String?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var onlyMedia by remember { mutableStateOf(true) }
    var all by remember { mutableStateOf(RequestLog.snapshot()) }
    var copied by remember { mutableStateOf(false) }
    val shown = if (onlyMedia) all.filter { it.looksLikeMedia || it.blocked } else all

    LaunchedEffect(copied) {
        if (copied) {
            delay(2_000L)
            copied = false
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainer
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("PEDIDOS DE LA PÁGINA", style = BrandTitle.copy(fontSize = MaterialTheme.typography.titleLarge.fontSize), color = MaterialTheme.colorScheme.onSurface)
                    Text("${all.size} registrados · ${all.count { it.detected }} videos · ${all.count { it.blocked }} bloqueados",
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = { RequestLog.clear(); all = emptyList() }) {
                    Icon(Icons.Default.DeleteSweep, contentDescription = "Borrar registro", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = { copy(context, RequestLog.export(shown, pageUrl)); copied = true }) {
                    Icon(
                        imageVector = if (copied) Icons.Default.Check else Icons.Default.ContentCopy,
                        contentDescription = if (copied) "Copiado" else "Copiar",
                        tint = MaterialTheme.colorScheme.tertiary
                    )
                }
            }
            Spacer(modifier = Modifier.padding(top = 8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = onlyMedia,
                    onClick = { onlyMedia = true },
                    label = { Text("Posibles videos") },
                    colors = chipColors()
                )
                FilterChip(
                    selected = !onlyMedia,
                    onClick = { onlyMedia = false },
                    label = { Text("Todo") },
                    colors = chipColors()
                )
            }
            Text(
                if (copied) "Lista copiada al portapapeles." else "Tocá play en el video, abrí esto y copiá la lista para revisarla.",
                style = MaterialTheme.typography.bodySmall,
                color = if (copied) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 8.dp)
            )
            LazyColumn(
                modifier = Modifier.heightIn(max = 480.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                items(shown.asReversed()) { entry -> EntryRow(entry) }
            }
            Spacer(modifier = Modifier.padding(bottom = 24.dp))
        }
    }
}

@Composable
private fun EntryRow(entry: RequestLog.Entry) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        val (label, color) = when {
            entry.detected -> "VIDEO" to MaterialTheme.colorScheme.tertiary
            entry.blocked -> "BLOQ" to MaterialTheme.colorScheme.onSurfaceVariant
            else -> entry.source.label.uppercase() to MaterialTheme.colorScheme.onSurfaceVariant
        }
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.widthIn(min = 52.dp).padding(end = 8.dp)
        )
        Text(
            entry.url,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            color = if (entry.blocked) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            maxLines = 3,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun chipColors() = FilterChipDefaults.filterChipColors(
    selectedContainerColor = MaterialTheme.colorScheme.primary,
    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
    labelColor = MaterialTheme.colorScheme.onSurfaceVariant
)

private fun copy(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("Castly diagnóstico", text))
}
