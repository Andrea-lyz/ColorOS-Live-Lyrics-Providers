package io.github.andrealtb.coloroslyrics.provider.universal.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.andrealtb.coloroslyrics.provider.universal.R
import io.github.andrealtb.coloroslyrics.provider.universal.UniversalLyricOffset
import kotlin.math.roundToInt

internal fun signedMs(value: Int): String = if (value > 0) "+$value" else value.toString()

/** Edits a lyric time offset in [UniversalLyricOffset.STEP_MS] steps; positive values delay the lyric (#31). */
@Composable
internal fun LyricOffsetDialog(
    title: String,
    label: String,
    initialMs: Int,
    minMs: Int,
    maxMs: Int,
    normalize: (Int) -> Int,
    description: String,
    onDismiss: () -> Unit,
    onSave: (Int) -> Unit,
    summary: ((Int) -> String)? = null
) {
    var value by remember(initialMs) { mutableStateOf(initialMs) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    stringResource(R.string.lyric_offset_value, signedMs(value)),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                )
                summary?.let { format ->
                    Text(
                        format(value),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                    )
                }
                Slider(
                    value = value.toFloat(),
                    onValueChange = { value = normalize(it.roundToInt()) },
                    valueRange = minMs.toFloat()..maxMs.toFloat()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { value = normalize(value - UniversalLyricOffset.STEP_MS) },
                        modifier = Modifier.weight(1f)
                    ) { Text("-${UniversalLyricOffset.STEP_MS}") }
                    OutlinedButton(onClick = { value = 0 }, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.lyric_offset_reset))
                    }
                    OutlinedButton(
                        onClick = { value = normalize(value + UniversalLyricOffset.STEP_MS) },
                        modifier = Modifier.weight(1f)
                    ) { Text("+${UniversalLyricOffset.STEP_MS}") }
                }
                Text(
                    description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(value) }) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}
