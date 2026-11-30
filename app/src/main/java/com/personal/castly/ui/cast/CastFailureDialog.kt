package com.personal.castly.ui.cast

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.personal.castly.cast.CastManager

/**
 * Aviso cuando un cast sale mal: la causa probable en palabras simples, opción de reintentar
 * y un botón para compartir el informe de diagnóstico. Va sobre cualquier pantalla.
 */
@Composable
fun CastFailureDialog() {
    val failure by CastManager.failure.collectAsStateWithLifecycle()
    val current = failure ?: return
    val context = LocalContext.current
    var shareUnavailable by remember(current) { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = CastManager::dismissFailure,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        title = { Text(current.title, color = MaterialTheme.colorScheme.onSurface) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(current.advice, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    "Si el problema persiste, podés compartir el informe de diagnóstico con el detalle técnico del envío.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp)
                )
                if (current.canRetry) {
                    OutlinedButton(
                        onClick = { if (!shareReport(context, current.report)) shareUnavailable = true },
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        modifier = Modifier.padding(top = 12.dp)
                    ) { Text("Compartir informe", color = MaterialTheme.colorScheme.onSurface) }
                }
                if (shareUnavailable) {
                    Text(
                        "No hay ninguna app instalada para compartir.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }
        },
        confirmButton = {
            if (current.canRetry) {
                Button(
                    onClick = CastManager::retryLastCast,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary)
                ) { Text("Reintentar") }
            } else {
                Button(
                    onClick = { if (!shareReport(context, current.report)) shareUnavailable = true },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary)
                ) { Text("Compartir informe") }
            }
        },
        dismissButton = {
            TextButton(onClick = CastManager::dismissFailure) { Text("Cerrar", color = MaterialTheme.colorScheme.onSurface) }
        }
    )
}

/** Abre el menú de compartir de Android con el informe (WhatsApp, mail, copiar...). Devuelve false si no hay app. */
fun shareReport(context: Context, report: String): Boolean {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, "Informe de Castly")
        putExtra(Intent.EXTRA_TEXT, report)
    }
    return try {
        context.startActivity(Intent.createChooser(send, "Mandar informe").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (e: ActivityNotFoundException) {
        false
    }
}
