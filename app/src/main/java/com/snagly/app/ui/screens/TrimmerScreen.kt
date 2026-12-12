package com.snagly.app.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.snagly.app.viewmodel.TrimmerUiState

@Composable
fun TrimmerScreen(
    state: TrimmerUiState,
    onPickVideo: (Uri, String) -> Unit,
    onUpdateRange: (Long, Long) -> Unit,
    onStartTrim: () -> Unit
) {
    val pickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            onPickVideo(uri, uri.lastPathSegment ?: "Selected Video")
        }
    }

    var startInput by remember(state.startSec) { mutableStateOf(state.startSec.toString()) }
    var endInput by remember(state.endSec) { mutableStateOf(state.endSec.toString()) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = "On-Device Video Trimmer",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "Powered by AndroidX Media3 Transformer. Trims locally and saves clips directly to Movies/Snagly.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Card(
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text(
                    text = "Source Clip",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = state.selectedTitle,
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.bodyLarge
                )
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedButton(
                    onClick = { pickerLauncher.launch("video/*") },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Pick Video from Device")
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedTextField(
                value = startInput,
                onValueChange = { raw ->
                    startInput = raw
                    val s = raw.toLongOrNull() ?: 0L
                    val e = endInput.toLongOrNull() ?: (s + 10L)
                    onUpdateRange(s, e)
                },
                label = { Text("Start (seconds)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = endInput,
                onValueChange = { raw ->
                    endInput = raw
                    val s = startInput.toLongOrNull() ?: 0L
                    val e = raw.toLongOrNull() ?: (s + 10L)
                    onUpdateRange(s, e)
                },
                label = { Text("End (seconds)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f)
            )
        }

        if (state.isTrimming) {
            Column {
                LinearProgressIndicator(
                    progress = { state.progress / 100f },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Exporting trimmed clip (${state.progress}%)...",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        state.error?.let { err ->
            Text(
                text = err,
                color = Color(0xFFEF4444),
                style = MaterialTheme.typography.bodySmall
            )
        }

        state.exportedUri?.let { uri ->
            Text(
                text = "Trimmed clip saved to Movies/Snagly ($uri)",
                color = Color(0xFF22C55E),
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium
            )
        }

        Button(
            onClick = onStartTrim,
            enabled = state.selectedUri != null && !state.isTrimming,
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
        ) {
            Text(if (state.isTrimming) "Trimming..." else "Trim & Save to Gallery")
        }
    }
}
