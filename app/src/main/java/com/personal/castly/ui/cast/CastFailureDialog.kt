package com.personal.castly.ui.cast

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.personal.castly.cast.CastManager

/**
 * Aviso cuando un cast sale mal: la causa probable en palabras simples y un botón para mandar el
 * informe (por WhatsApp, por ejemplo) a quien ayuda con la app. Va sobre cualquier pantalla.
 */
@Composable
fun CastFailureDialog() {
    val failure by CastManager.failure.collectAsStateWithLifecycle()
    val current = failure ?: return
    val context = LocalContext.current

    AlertDialog(
        onDismissRequest = CastManager::dismissFailure,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        title = { Text(current.title, color = MaterialTheme.colorScheme.onSurface) },
        text = {
            Column {
                Text(current.advice, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    "Si no se arregla, mandá el informe a quien te ayuda con la app: ahí dice qué pasó con el TV.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp)
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { shareReport(context, current.report) },
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary)
            ) { Text("Mandar informe") }
        },
        dismissButton = {
            TextButton(onClick = CastManager::dismissFailure) { Text("Cerrar", color = MaterialTheme.colorScheme.onSurface) }
        }
    )
}

/** Abre el menú de compartir de Android con el informe (WhatsApp, mail, copiar...). */
fun shareReport(context: Context, report: String) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, "Informe de Castly")
        putExtra(Intent.EXTRA_TEXT, report)
    }
    try {
        context.startActivity(Intent.createChooser(send, "Mandar informe").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, "No hay ninguna app para compartir", Toast.LENGTH_SHORT).show()
    }
}
