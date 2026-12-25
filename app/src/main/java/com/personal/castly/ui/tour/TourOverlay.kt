package com.personal.castly.ui.tour

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.personal.castly.ui.theme.Castly
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** Avisa a la visita dónde está este control en la pantalla. */
fun Modifier.tourTarget(target: TourTarget): Modifier = composed {
    val tour = LocalTour.current
    DisposableEffect(tour, target) { onDispose { tour.targets.remove(target) } }
    onGloballyPositioned { coordinates ->
        val bounds = coordinates.boundsInRoot()
        if (bounds.isEmpty) tour.targets.remove(target) else tour.targets[target] = bounds
    }
}

private class StepText(val title: String, val body: String)

/**
 * Visita guiada: oscurece la pantalla menos el control que hay que tocar, que sigue funcionando.
 * @param atHome si Inicio está a la vista (y no el navegador).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TourOverlay(tour: TourState, atHome: Boolean) {
    val step = tour.step ?: return
    val context = LocalContext.current
    var onWifi by remember { mutableStateOf(isOnLocalNetwork(context)) }
    LaunchedEffect(step) {
        while (step == TourStep.WIFI) {
            onWifi = isOnLocalNetwork(context)
            delay(1_000)
        }
    }

    val target = when (step) {
        TourStep.WIFI, TourStep.PLAY -> null
        TourStep.SEARCH -> TourTarget.SEARCH
        TourStep.SEND -> TourTarget.SEND
        TourStep.REMOTE -> TourTarget.MINI_PLAYER
        TourStep.SOURCES -> if (atHome) TourTarget.SOURCES else TourTarget.HOME_BUTTON
    }
    val text = when (step) {
        TourStep.WIFI -> StepText(
            "Conectate al Wi-Fi de tu TV",
            if (onWifi) {
                "Listo, estás en Wi-Fi. Fijate que la TV esté prendida y en la misma red."
            } else {
                "Ahora no estás en Wi-Fi. La TV y el celular tienen que estar en la misma red."
            }
        )
        TourStep.SEARCH -> StepText(
            "Abrí una página con video",
            "Escribí qué buscar o pegá un enlace acá. El globo de la derecha abre el navegador."
        )
        TourStep.PLAY -> StepText(
            "Dale play al video",
            "Reproducilo en la página. Castly lo encuentra solo."
        )
        TourStep.SEND -> StepText(
            "Tocá «Enviar al TV»",
            "Encontré el video. Después elegí tu TV en la lista."
        )
        TourStep.REMOTE -> StepText(
            "Manejalo desde acá",
            "Tocá la barra para volver al control remoto cuando quieras: pausa, volumen y adelantar."
        )
        TourStep.SOURCES -> if (atHome) {
            StepText(
                "También podés mandar otras cosas",
                "De izquierda a derecha: a otro navegador con un QR, la pantalla del celular, un video guardado y listas IPTV."
            )
        } else {
            StepText("Volvé al inicio", "Tocá la casita: falta mostrarte qué más podés mandar.")
        }
    }

    val density = LocalDensity.current
    var origin by remember { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(Size.Zero) }
    val margin = with(density) { 6.dp.toPx() }
    val hole = target?.let { tour.targets[it] }?.translate(-origin.x, -origin.y)?.inflate(margin)
        // Los controles de ancho completo no dejan que el borde se salga de la pantalla
        ?.intersect(Rect(Offset.Zero, size).deflate(margin / 2))
    // En el navegador hay que poder usar la página: ahí se señala sin tapar ni frenar los toques.
    // Con el buscador fuera de la vista tampoco: hay que poder bajar o subir hasta encontrarlo
    val blocks = step == TourStep.WIFI || (step == TourStep.SEARCH && hole != null) || (step == TourStep.SOURCES && atHome)
    val dim by animateFloatAsState(
        when {
            step == TourStep.PLAY -> 0f
            blocks -> 0.72f
            else -> 0.35f
        },
        label = "tourDim"
    )

    // Mientras busca el video, la tarjeta va sobre la barra de dirección: arriba suele estar el reproductor
    val floor = if (step == TourStep.PLAY) tour.targets[TourTarget.HOME_BUTTON]?.let { it.top - origin.y } else null
    val ring = MaterialTheme.colorScheme.primary

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned {
                origin = it.positionInRoot()
                size = Size(it.size.width.toFloat(), it.size.height.toFloat())
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val shade = Path().apply {
                fillType = PathFillType.EvenOdd
                addRect(Rect(Offset.Zero, this@Canvas.size))
                hole?.let { addRoundRect(RoundRect(it, CornerRadius(20.dp.toPx()))) }
            }
            drawPath(shade, Color.Black.copy(alpha = dim))
            hole?.let {
                drawRoundRect(ring, it.topLeft, it.size, CornerRadius(20.dp.toPx()), Stroke(3.dp.toPx()))
            }
        }
        if (blocks) blockedAreas(hole, size).forEach { TouchBlocker(it) }

        TourCardPlace(hole = hole, floor = floor) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, Castly.colors.divider),
                shadowElevation = 8.dp,
                modifier = Modifier
                    .widthIn(max = 420.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite }
                    .pointerInput(Unit) {} // un toque en la tarjeta no pasa a la página de atrás
            ) {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(start = 18.dp, end = 10.dp, top = 6.dp, bottom = 10.dp)
                ) {
                    Row(modifier = Modifier.heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Paso ${step.ordinal + 1} de ${TourStep.entries.size}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        if (step != TourStep.SOURCES || !atHome) {
                            TextButton(onClick = tour::finish) {
                                Text("Salir", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (step == TourStep.WIFI) {
                            Box(
                                Modifier
                                    .size(10.dp)
                                    .background(if (onWifi) Color(0xFF22C55E) else MaterialTheme.colorScheme.error, CircleShape)
                            )
                        }
                        Text(
                            text = text.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.semantics { heading() }
                        )
                    }
                    Text(
                        text = text.body,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp, end = 8.dp, bottom = 8.dp)
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        when {
                            step == TourStep.WIFI && onWifi -> Button(onClick = tour::next) { Text("Seguir") }
                            step == TourStep.WIFI -> {
                                Button(onClick = { openWifiSettings(context) }) { Text("Abrir Wi-Fi") }
                                OutlinedButton(onClick = tour::next) { Text("Seguir igual", color = Castly.colors.accentText) }
                            }
                            step == TourStep.SOURCES && atHome -> Button(onClick = tour::next) { Text("Listo") }
                            step != TourStep.SOURCES -> OutlinedButton(onClick = tour::next) {
                                Text("Saltar este paso", color = Castly.colors.accentText)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Los cuatro rectángulos alrededor del hueco; sin hueco, la pantalla entera. */
internal fun blockedAreas(hole: Rect?, size: Size): List<Rect> {
    val all = Rect(Offset.Zero, size)
    if (size.isEmpty()) return emptyList()
    val h = hole?.intersect(all)?.takeUnless { it.isEmpty } ?: return listOf(all)
    return listOf(
        Rect(0f, 0f, size.width, h.top),
        Rect(0f, h.bottom, size.width, size.height),
        Rect(0f, h.top, h.left, h.bottom),
        Rect(h.right, h.top, size.width, h.bottom)
    ).filterNot { it.isEmpty }
}

@Composable
private fun TouchBlocker(area: Rect) {
    val density = LocalDensity.current
    Box(
        Modifier
            .offset { IntOffset(area.left.roundToInt(), area.top.roundToInt()) }
            .size(with(density) { area.width.toDp() }, with(density) { area.height.toDp() })
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } } }
    )
}

/** Pone la tarjeta debajo del hueco si entra, si no arriba; sin hueco, abajo de todo o apoyada en [floor]. */
@Composable
private fun TourCardPlace(hole: Rect?, floor: Float?, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val insets = WindowInsets.safeDrawing
    val gap = with(density) { 14.dp.roundToPx() }
    val left = insets.getLeft(density, direction)
    val right = insets.getRight(density, direction)
    val top = insets.getTop(density)
    val bottom = insets.getBottom(density)
    Layout(content = content, modifier = Modifier.fillMaxSize()) { measurables, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val low = top + gap
        val high = minOf(height - bottom, floor?.roundToInt() ?: height) - gap
        val below = if (hole == null) 0 else high - (hole.bottom.roundToInt() + gap)
        val above = if (hole == null) 0 else hole.top.roundToInt() - gap - low
        val room = if (hole == null) high - low else maxOf(below, above)
        val card = measurables.single().measure(
            constraints.copy(
                minWidth = 0,
                minHeight = 0,
                maxWidth = (width - left - right - gap * 2).coerceAtLeast(0),
                maxHeight = room.coerceAtLeast(0)
            )
        )
        val y = when {
            hole != null && below >= card.height -> hole.bottom.roundToInt() + gap
            hole != null -> hole.top.roundToInt() - gap - card.height
            else -> high - card.height
        }
        layout(width, height) {
            card.place(left + (width - left - right - card.width) / 2, y.coerceAtLeast(low))
        }
    }
}

private fun isOnLocalNetwork(context: Context): Boolean {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
    val capabilities = manager.activeNetwork?.let(manager::getNetworkCapabilities) ?: return false
    return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
}

private fun openWifiSettings(context: Context) {
    runCatching { context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}
