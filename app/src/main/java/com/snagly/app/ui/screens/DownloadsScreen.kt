package com.snagly.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.snagly.app.data.db.DownloadEntity
import com.snagly.app.domain.DownloadStatus
import java.util.Locale

@Composable
fun DownloadsScreen(
    downloads: List<DownloadEntity>,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onCancel: (String) -> Unit,
    onDelete: (String) -> Unit,
    onSendToTrimmer: (DownloadEntity) -> Unit
) {
    if (downloads.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(24.dp)
            ) {
                Text(
                    text = "No downloads yet",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Use the Browser tab, share a link from Chrome, or tap the floating bubble to detect and download videos.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        items(downloads, key = { it.id }) { item ->
            DownloadRowCard(
                item = item,
                onPause = { onPause(item.id) },
                onResume = { onResume(item.id) },
                onCancel = { onCancel(item.id) },
                onDelete = { onDelete(item.id) },
                onTrim = { onSendToTrimmer(item) }
            )
        }
    }
}

@Composable
private fun DownloadRowCard(
    item: DownloadEntity,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
    onTrim: () -> Unit
) {
    val isActive = item.status == DownloadStatus.DOWNLOADING.name ||
        item.status == DownloadStatus.QUEUED.name ||
        item.status == DownloadStatus.TRIMMING.name
    val isCompleted = item.status == DownloadStatus.COMPLETED.name

    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = item.title,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = item.qualityLabel,
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(start = 8.dp)
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            if (!isCompleted) {
                LinearProgressIndicator(
                    progress = { (item.progress.coerceIn(0, 100)) / 100f },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(6.dp))
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val statusLabel = when (item.status) {
                    DownloadStatus.DOWNLOADING.name -> if (item.speedBps > 0) "${item.progress}% · ${formatSpeed(item.speedBps)}" else "Downloading ${item.progress}%..."
                    DownloadStatus.COMPLETED.name -> "Saved (${formatSize(item.totalBytes)})"
                    DownloadStatus.PAUSED.name -> "Paused at ${item.progress}%"
                    DownloadStatus.FAILED.name -> item.errorMessage ?: "Failed"
                    DownloadStatus.TRIMMING.name -> "Remuxing / Saving..."
                    else -> item.status
                }
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (item.status == DownloadStatus.FAILED.name) Color(0xFFEF4444)
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (isCompleted && item.outputUri != null) {
                        if (item.streamKind != "AUDIO") {
                            OutlinedButton(onClick = onTrim) {
                                Text("Trim")
                            }
                        }
                        TextButton(onClick = onDelete) {
                            Text("Remove")
                        }
                    } else if (isActive) {
                        OutlinedButton(onClick = onPause) { Text("Pause") }
                        TextButton(onClick = onCancel) { Text("Cancel", color = Color(0xFFEF4444)) }
                    } else {
                        OutlinedButton(onClick = onResume) { Text("Resume") }
                        TextButton(onClick = onDelete) { Text("Delete", color = Color(0xFFEF4444)) }
                    }
                }
            }
        }
    }
}

private fun formatSpeed(bps: Long): String {
    if (bps <= 0L) return "0 KB/s"
    val kbps = bps / 1024.0
    return if (kbps >= 1024.0) String.format(Locale.US, "%.1f MB/s", kbps / 1024.0)
    else String.format(Locale.US, "%d KB/s", kbps.toInt())
}

private fun formatSize(bytes: Long): String {
    if (bytes <= 0L) return "Saved"
    val mb = bytes / (1024.0 * 1024.0)
    return String.format(Locale.US, "%.1f MB", mb)
}
