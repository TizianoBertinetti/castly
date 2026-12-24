package com.personal.castly.ui.cast

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.personal.castly.core.stream.LocalMediaReader
import com.personal.castly.core.stream.StreamChoice
import com.personal.castly.core.stream.StreamOptions
import com.personal.castly.core.stream.Subtitles
import com.personal.castly.core.stream.convert.ConvertMode
import com.personal.castly.core.subtitles.OpenSubtitles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Calidad, audio, subtítulos (multi-idioma o archivo local) y desfase para elegir antes de
 * mandar o mientras se ve.
 */
@Composable
fun StreamChoicePicker(
    options: StreamOptions,
    choice: StreamChoice,
    subtitlesDefault: Boolean,
    onChange: (StreamChoice) -> Unit,
    modifier: Modifier = Modifier,
    canResetAutoQuality: Boolean = false,
    onPickLocalSubtitle: (() -> Unit)? = null,
    /** La TV es DLNA: el celular puede convertir lo que ella no entiende. */
    canConvert: Boolean = false,
    /** Título del video, para buscarle subtítulos en internet. */
    videoTitle: String? = null
) {
    var searching by rememberSaveable { mutableStateOf(false) }
    if (searching) {
        SubtitleSearchDialog(
            videoTitle = videoTitle.orEmpty(),
            onPicked = { uri, label ->
                searching = false
                onChange(choice.copy(subtitles = true, subtitleUrl = uri, subtitleLabel = label, subtitleOffsetMs = 0L))
            },
            onDismiss = { searching = false }
        )
    }
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (options.heights.size > 1) {
            ChoiceRow("Calidad") {
                Chip("Auto", choice.maxHeight == null) {
                    if (choice.maxHeight != null || canResetAutoQuality) onChange(choice.copy(maxHeight = null))
                }
                options.heights.forEach { height ->
                    Chip("${height}p", choice.maxHeight == height) {
                        if (choice.maxHeight != height) onChange(choice.copy(maxHeight = height))
                    }
                }
            }
        }
        if (options.audios.size > 1) {
            ChoiceRow("Audio") {
                Chip("Auto", choice.audioKey == null) {
                    if (choice.audioKey != null) onChange(choice.copy(audioKey = null))
                }
                options.audios.forEach { audio ->
                    Chip(audio.label, choice.audioKey == audio.key) {
                        if (choice.audioKey != audio.key) onChange(choice.copy(audioKey = audio.key))
                    }
                }
            }
        }
        // Lo recordado de la serie viene solo con el nombre de la pista: se busca la de este capítulo
        val explicitUrl = choice.subtitleUrl
            ?: options.subtitles.firstOrNull { choice.subtitles == true && it.label == choice.subtitleLabel }?.url
        val showSubtitlesRow = options.subtitles.isNotEmpty() || options.hasSpanishSubtitles ||
            explicitUrl != null || onPickLocalSubtitle != null
        val subsActive = choice.subtitles != false &&
            (explicitUrl != null || ((choice.subtitles ?: subtitlesDefault) && options.hasSpanishSubtitles))
        if (showSubtitlesRow) {
            ChoiceRow("Subtítulos") {
                Chip("No", !subsActive) {
                    if (subsActive || choice.subtitles != false || explicitUrl != null || choice.subtitleOffsetMs != 0L) {
                        onChange(choice.copy(subtitles = false, subtitleUrl = null, subtitleLabel = null, subtitleOffsetMs = 0L))
                    }
                }
                when {
                    options.subtitles.size > 1 && options.hasSpanishSubtitles -> {
                        Chip("Auto", subsActive && explicitUrl == null) {
                            onChange(choice.copy(subtitles = true, subtitleUrl = null, subtitleLabel = null))
                        }
                        options.subtitles.forEach { sub ->
                            Chip(sub.label, subsActive && explicitUrl == sub.url) {
                                onChange(choice.copy(subtitles = true, subtitleUrl = sub.url, subtitleLabel = sub.label))
                            }
                        }
                    }
                    options.subtitles.isNotEmpty() -> {
                        options.subtitles.forEach { sub ->
                            val autoMatched = explicitUrl == null && subsActive &&
                                options.subtitles.size == 1 && options.hasSpanishSubtitles
                            Chip(sub.label, subsActive && (explicitUrl == sub.url || autoMatched)) {
                                onChange(choice.copy(subtitles = true, subtitleUrl = sub.url, subtitleLabel = sub.label))
                            }
                        }
                    }
                    options.hasSpanishSubtitles -> {
                        Chip("Español", subsActive && explicitUrl == null) {
                            if (!subsActive || explicitUrl != null) {
                                onChange(choice.copy(subtitles = true, subtitleUrl = null, subtitleLabel = null))
                            }
                        }
                    }
                }
                if (explicitUrl != null && options.subtitles.none { it.url == explicitUrl }) {
                    Chip("Archivo: ${choice.subtitleLabel ?: "Subtítulo"}", subsActive) { }
                }
                if (onPickLocalSubtitle != null) {
                    Chip("+ Archivo", selected = false, onClick = onPickLocalSubtitle)
                }
                if (videoTitle != null && OpenSubtitles.available) {
                    Chip("Buscar en internet", selected = false) { searching = true }
                }
            }
        }
        val canAdjustOffset = subsActive &&
            (options.subtitles.isNotEmpty() || options.hasSpanishSubtitles || explicitUrl != null)
        if (canAdjustOffset) {
            val shift = choice.subtitleOffsetMs
            fun shiftBy(deltaMs: Long) {
                val clamped = (shift + deltaMs).coerceIn(Subtitles.MIN_OFFSET_MS, Subtitles.MAX_OFFSET_MS)
                onChange(choice.copy(subtitles = true, subtitleOffsetMs = clamped))
            }
            ChoiceRow("Desfase") {
                Chip("-1s", selected = false, enabled = shift > Subtitles.MIN_OFFSET_MS) { shiftBy(-1_000L) }
                Chip("-0.5s", selected = false, enabled = shift > Subtitles.MIN_OFFSET_MS) { shiftBy(-500L) }
                Chip(Subtitles.formatOffset(shift), selected = shift != 0L) {
                    if (shift != 0L) onChange(choice.copy(subtitles = true, subtitleOffsetMs = 0L))
                }
                Chip("+0.5s", selected = false, enabled = shift < Subtitles.MAX_OFFSET_MS) { shiftBy(500L) }
                Chip("+1s", selected = false, enabled = shift < Subtitles.MAX_OFFSET_MS) { shiftBy(1_000L) }
            }
        }
        if (canConvert) {
            val conversion = choice.conversion
            if (subsActive) {
                ChoiceRow("Los muestra") {
                    Chip("La tele", !conversion.burnSubtitles) {
                        if (conversion.burnSubtitles) onChange(choice.copy(conversion = conversion.copy(burnSubtitles = false)))
                    }
                    Chip("El celular, sobre la imagen", conversion.burnSubtitles) {
                        if (!conversion.burnSubtitles) onChange(choice.copy(conversion = conversion.copy(burnSubtitles = true)))
                    }
                }
            }
            ChoiceRow("Convertir") {
                listOf(ConvertMode.NONE to "No", ConvertMode.AUDIO to "Sonido", ConvertMode.ALL to "Sonido e imagen").forEach { (mode, label) ->
                    Chip(label, conversion.mode == mode) {
                        if (conversion.mode != mode) onChange(choice.copy(conversion = conversion.copy(mode = mode)))
                    }
                }
            }
            val help = when {
                conversion.burnSubtitles && subsActive || conversion.mode == ConvertMode.ALL ->
                    "Usa más batería y el celular se calienta. Se recuerda para esta tele."
                subsActive && conversion.mode == ConvertMode.NONE ->
                    "Si la tele no los muestra, o el canal es en vivo, elegí que los ponga el celular."
                conversion.mode == ConvertMode.AUDIO -> "Para cuando se ve pero no se escucha. Se recuerda para esta tele."
                else -> null
            }
            if (help != null) {
                Text(help, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Selector SAF de archivos de subtítulos compartible entre [CastDeviceSheet] y [RemoteControlSheet]. */
@Composable
internal fun rememberLocalSubtitlePicker(
    onPicked: (uri: String, label: String) -> Unit
): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val onPickedLatest by rememberUpdatedState(onPicked)
    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val parsed = withContext(Dispatchers.IO) {
                LocalMediaReader.persistReadPermission(context, uri)
                val uriStr = uri.toString()
                val cues = LocalMediaReader.readSubtitleCues(context, uriStr) ?: return@withContext null
                val label = LocalMediaReader.displayName(context, uriStr) ?: "Subtítulo"
                cues to label
            }
            if (parsed == null) {
                Toast.makeText(
                    context,
                    "No se pudo leer ese archivo como subtítulo (.srt, .vtt, .ass o .ttml)",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                onPickedLatest(uri.toString(), parsed.second)
            }
        }
    }
    return { launcher.launch(arrayOf("*/*")) }
}

@Composable
private fun ChoiceRow(label: String, chips: @Composable () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.widthIn(min = 72.dp).padding(end = 12.dp)
        )
        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState())
                .padding(end = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) { chips() }
    }
}

@Composable
private fun Chip(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        enabled = enabled,
        label = { Text(label) },
        shape = CircleShape,
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primary,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimary
        )
    )
}
