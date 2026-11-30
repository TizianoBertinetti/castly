package com.personal.castly.ui.home

import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.personal.castly.data.history.CastHistoryEntry
import com.personal.castly.ui.theme.Castly
import com.personal.castly.ui.theme.tabular
import java.time.LocalDate

/** Amarillo cálido del saludo interactivo sobre encabezados oscuros. */
private val SplashYellow = Color(0xFFFFEB3B)

/** Saludo/splash del encabezado: arranca con el del día (o el primero) y cambia al tocarlo. */
@Composable
fun SplashText(modifier: Modifier = Modifier) {
    var text by rememberSaveable {
        mutableStateOf(Splashes.specialFor(LocalDate.now()) ?: Splashes.messages.first())
    }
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
            scale.animateTo(1.06f, animationSpec = tween(220, easing = FastOutSlowInEasing))
            scale.animateTo(1f, animationSpec = tween(220, easing = FastOutSlowInEasing))
        } else {
            scale.snapTo(1f)
        }
    }

    val isLight = Castly.colors.isLight
    val shadowPx = with(LocalDensity.current) { 1.dp.toPx() }
    val textColor = if (isLight) Castly.colors.accentText else SplashYellow
    val textStyle = if (isLight) {
        MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
    } else {
        MaterialTheme.typography.labelMedium.copy(
            fontWeight = FontWeight.Bold,
            shadow = Shadow(Color(0xD90B0B0B), Offset(shadowPx, shadowPx), shadowPx)
        )
    }

    Text(
        text = text,
        style = textStyle,
        color = textColor,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .scale(scale.value)
            .clickable(
                onClickLabel = "Cambiar frase",
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { text = Splashes.next(text) }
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
    onRemove: (CastHistoryEntry) -> Unit,
    horizontalPadding: androidx.compose.ui.unit.Dp = 16.dp,
    showTitle: Boolean = true
) {
    Column {
        if (showTitle) {
            Text(
                "Seguir viendo",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(start = horizontalPadding, bottom = 8.dp)
            )
        }
        LazyRow(
            contentPadding = PaddingValues(horizontal = horizontalPadding),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(entries, key = { "${it.castAtMs}-${it.streamUrl.hashCode()}" }) { entry ->
                RecentCastCard(
                    entry = entry,
                    onRecast = { onRecast(entry) },
                    onRecastFromStart = { onRecastFromStart(entry) },
                    onQueue = { onQueue(entry) },
                    onOpenPage = { onOpenPage(entry) },
                    onRemove = { onRemove(entry) }
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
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
    val cardWidth = (214f * LocalDensity.current.fontScale.coerceIn(1f, 1.35f)).dp
    val resumeAt = entry.resumeAtMs

    Box {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, Castly.colors.divider),
            modifier = Modifier
                .width(cardWidth)
                .combinedClickable(
                    onClick = onRecast,
                    onLongClick = { menu = true },
                    onLongClickLabel = "Opciones de ${entry.title}"
                )
        ) {
            Column {
                Row(
                    modifier = Modifier.padding(start = 10.dp, end = 2.dp, top = 9.dp, bottom = 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(10.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.PlayArrow,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = entry.title,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = resumeAt?.let { "Quedó en ${clock(it)}" }
                                ?: listOfNotNull(siteName(entry.pageUrl), entry.deviceName).joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall.tabular(),
                            color = if (resumeAt != null) Castly.colors.accentText else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(
                        onClick = { menu = true },
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.MoreVert,
                            contentDescription = "Opciones de ${entry.title}",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
                if (resumeAt != null && entry.durationMs > 0L) {
                    LinearProgressIndicator(
                        progress = { (resumeAt.toFloat() / entry.durationMs).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(2.dp),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        drawStopIndicator = {}
                    )
                }
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(
                text = { Text(resumeAt?.let { "Seguir desde ${clock(it)}" } ?: "Mandar al TV") },
                onClick = { menu = false; onRecast() }
            )
            if (resumeAt != null) {
                DropdownMenuItem(
                    text = { Text("Desde el principio") },
                    onClick = { menu = false; onRecastFromStart() }
                )
            }
            DropdownMenuItem(
                text = { Text("Agregar a la cola") },
                onClick = { menu = false; onQueue() }
            )
            if (entry.pageUrl != null) {
                DropdownMenuItem(
                    text = { Text("Abrir la página") },
                    onClick = { menu = false; onOpenPage() }
                )
            }
            DropdownMenuItem(
                text = { Text("Sacar de la lista") },
                onClick = { menu = false; onRemove() }
            )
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
