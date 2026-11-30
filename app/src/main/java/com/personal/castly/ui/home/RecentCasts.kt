package com.personal.castly.ui.home

import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.IconButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.personal.castly.data.history.CastHistoryEntry

/** Amarillo de los mensajes de Minecraft, con sombra para leerse sobre el rojo y el negro. */
private val SplashYellow = Color(0xFFFFEB3B)

/** El mensaje amarillo del encabezado: inclinado. Anima una vez al entrar o cambiar y respeta reducir animaciones. */
@Composable
fun SplashText(modifier: Modifier = Modifier) {
    var text by rememberSaveable { mutableStateOf(Splashes.pick()) }
    val scale = remember { Animatable(1f) }
    val context = LocalContext.current
    val reduceMotion = remember(context) {
        runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1.0f
            ) == 0f
        }.getOrDefault(false)
    }

    LaunchedEffect(text) {
        if (!reduceMotion) {
            scale.snapTo(1f)
            scale.animateTo(1.08f, animationSpec = tween(250, easing = FastOutSlowInEasing))
            scale.animateTo(1f, animationSpec = tween(250, easing = FastOutSlowInEasing))
        } else {
            scale.snapTo(1f)
        }
    }

    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall.copy(
            fontWeight = FontWeight.Bold,
            shadow = Shadow(Color(0xCC1A1A1A), Offset(2f, 2f), 0f)
        ),
        color = SplashYellow,
        maxLines = 1,
        modifier = modifier
            .rotate(-12f)
            .scale(scale.value)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { text = Splashes.next(text) }
    )
}

/** "Últimos enviados": tocar uno lo vuelve a mandar al TV; mantenerlo apretado da más opciones. */
@Composable
fun RecentCastsRow(
    entries: List<CastHistoryEntry>,
    onRecast: (CastHistoryEntry) -> Unit,
    onRecastFromStart: (CastHistoryEntry) -> Unit,
    onQueue: (CastHistoryEntry) -> Unit,
    onOpenPage: (CastHistoryEntry) -> Unit,
    onRemove: (CastHistoryEntry) -> Unit
) {
    Column {
        Text(
            "Últimos enviados",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, bottom = 8.dp)
        )
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(entries, key = { "${it.castAtMs}-${it.streamUrl.hashCode()}" }) { entry ->
                RecentCastCard(
                    entry,
                    onRecast = { onRecast(entry) },
                    onRecastFromStart = { onRecastFromStart(entry) },
                    onQueue = { onQueue(entry) },
                    onOpenPage = { onOpenPage(entry) },
                    onRemove = { onRemove(entry) }
                )
            }
        }
        Spacer(modifier = Modifier.height(12.dp))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RecentCastCard(
    entry: CastHistoryEntry,
    onRecast: () -> Unit,
    onRecastFromStart: () -> Unit,
    onQueue: () -> Unit,
    onOpenPage: () -> Unit,
    onRemove: () -> Unit
) {
    var menu by remember { mutableStateOf(false) }
    Box {
        Row(
            modifier = Modifier
                .width(240.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .combinedClickable(onClick = onRecast, onLongClick = { menu = true }, onLongClickLabel = "Más opciones")
                .padding(start = 12.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier.size(40.dp).background(MaterialTheme.colorScheme.primary, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.PlayArrow, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimary)
            }
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    entry.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                val resumeAt = entry.resumeAtMs
                Text(
                    resumeAt?.let { "Quedó en ${clock(it)}" } ?: listOfNotNull(siteName(entry.pageUrl), entry.deviceName).joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (resumeAt != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (resumeAt != null) {
                    LinearProgressIndicator(
                        progress = { (resumeAt.toFloat() / entry.durationMs).coerceIn(0f, 1f) },
                        modifier = Modifier.padding(top = 4.dp).fillMaxWidth().height(3.dp),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                        drawStopIndicator = {}
                    )
                }
            }
            IconButton(
                onClick = { menu = true },
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    Icons.Default.MoreVert,
                    contentDescription = "Opciones de ${entry.title}",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(
                text = { Text(entry.resumeAtMs?.let { "Seguir desde ${clock(it)}" } ?: "Mandar al TV") },
                onClick = { menu = false; onRecast() }
            )
            if (entry.resumeAtMs != null) DropdownMenuItem(text = { Text("Desde el principio") }, onClick = { menu = false; onRecastFromStart() })
            DropdownMenuItem(text = { Text("Agregar a la cola") }, onClick = { menu = false; onQueue() })
            if (entry.pageUrl != null) DropdownMenuItem(text = { Text("Abrir la página") }, onClick = { menu = false; onOpenPage() })
            DropdownMenuItem(text = { Text("Sacar de la lista") }, onClick = { menu = false; onRemove() })
        }
    }
}

/** 47:12 o 1:05:30. */
internal fun clock(ms: Long): String {
    val total = ms / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val sec = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

private fun siteName(url: String?): String? =
    url?.let { runCatching { java.net.URI(it).host }.getOrNull() }?.removePrefix("www.")?.removePrefix("m.")
