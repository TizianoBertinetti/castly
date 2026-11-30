package com.personal.castly.ui.cast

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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.personal.castly.core.stream.StreamChoice
import com.personal.castly.core.stream.StreamOptions

/**
 * Calidad, audio y subtítulos para elegir antes de mandar (o mientras se ve). Solo muestra las
 * filas que tienen algo para elegir: un MP4 suelto no muestra nada.
 */
@Composable
fun StreamChoicePicker(
    options: StreamOptions,
    choice: StreamChoice,
    subtitlesDefault: Boolean,
    onChange: (StreamChoice) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (options.heights.size > 1) {
            ChoiceRow("Calidad") {
                Chip("Auto", choice.maxHeight == null) { onChange(choice.copy(maxHeight = null)) }
                options.heights.forEach { height ->
                    Chip("${height}p", choice.maxHeight == height) { onChange(choice.copy(maxHeight = height)) }
                }
            }
        }
        if (options.audios.size > 1) {
            ChoiceRow("Audio") {
                Chip("Auto", choice.audioKey == null) { onChange(choice.copy(audioKey = null)) }
                options.audios.forEach { audio ->
                    Chip(audio.label, choice.audioKey == audio.key) { onChange(choice.copy(audioKey = audio.key)) }
                }
            }
        }
        if (options.hasSpanishSubtitles) {
            val on = choice.subtitles ?: subtitlesDefault
            ChoiceRow("Subtítulos") {
                Chip("No", !on) { onChange(choice.copy(subtitles = false)) }
                Chip("Español", on) { onChange(choice.copy(subtitles = true)) }
            }
        }
    }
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
private fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label) },
        shape = CircleShape,
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primary,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimary
        )
    )
}
