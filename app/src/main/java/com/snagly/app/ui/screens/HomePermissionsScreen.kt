package com.snagly.app.ui.screens

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.snagly.app.domain.FetchedVideoInfo
import com.snagly.app.domain.VideoQualityOption
import com.snagly.app.util.PermissionStatus
import com.snagly.app.util.PermissionsHelper
import com.snagly.app.viewmodel.QuickFetchUiState

@Composable
fun HomePermissionsScreen(
    permissions: PermissionStatus,
    overlayRunning: Boolean,
    quickFetch: QuickFetchUiState,
    onUrlChange: (String) -> Unit,
    onFetchUrl: (String) -> Unit,
    onEnqueueQuality: (FetchedVideoInfo, VideoQualityOption) -> Unit,
    onOpenBrowserTab: () -> Unit,
    onRequestOverlayPermission: () -> Unit,
    onRequestRuntimePermissions: () -> Unit,
    onToggleOverlayService: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    var showOverlayPopup by remember { mutableStateOf(false) }

    if (showOverlayPopup) {
        AlertDialog(
            onDismissRequest = { showOverlayPopup = false },
            title = { Text("Allow Floating Bubble?") },
            text = {
                Text(
                    "Android requires one tap on the \"Display over other apps\" toggle for Snagly so the floating circle stays visible above your browser. " +
                        "You do not need to search settings manually—tapping Continue opens Snagly's toggle directly."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showOverlayPopup = false
                        onRequestOverlayPermission()
                    }
                ) {
                    Text("Continue")
                }
            },
            dismissButton = {
                TextButton(onClick = { showOverlayPopup = false }) {
                    Text("Not Now")
                }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "Snagly Video Downloader",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "Browse in the Browser tab for automatic video detection, share any link from Chrome to Snagly, or launch the floating bubble.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // Quick URL Detector Card
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Quick Background Detector",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    TextButton(onClick = onOpenBrowserTab) {
                        Icon(
                            imageVector = Icons.Default.Public,
                            contentDescription = null,
                            modifier = Modifier.padding(end = 4.dp)
                        )
                        Text("Open Browser")
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = quickFetch.urlInput,
                        onValueChange = onUrlChange,
                        placeholder = { Text("Paste page, .mp4, .m3u8, or .mpd link") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Search
                        ),
                        keyboardActions = KeyboardActions(
                            onSearch = {
                                keyboard?.hide()
                                onFetchUrl(quickFetch.urlInput)
                            }
                        ),
                        trailingIcon = {
                            IconButton(
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    val clip = cm?.primaryClip?.takeIf { it.itemCount > 0 }
                                        ?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
                                    val url = PermissionsHelper.extractFirstHttpUrl(clip) ?: clip
                                    if (url.isNotBlank()) {
                                        onUrlChange(url)
                                        onFetchUrl(url)
                                    }
                                }
                            ) {
                                Icon(Icons.Default.ContentPaste, contentDescription = "Paste")
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )

                    Button(
                        onClick = {
                            keyboard?.hide()
                            onFetchUrl(quickFetch.urlInput)
                        },
                        enabled = quickFetch.urlInput.isNotBlank() && !quickFetch.isLoading,
                        modifier = Modifier.height(52.dp)
                    ) {
                        Icon(Icons.Default.Search, contentDescription = "Detect")
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Detect")
                    }
                }

                if (quickFetch.isLoading) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    if (quickFetch.stageText.isNotBlank()) {
                        Text(
                            text = quickFetch.stageText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                quickFetch.error?.let { err ->
                    Text(
                        text = err,
                        color = Color(0xFFEF4444),
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                quickFetch.queuedMessage?.let { msg ->
                    Text(
                        text = msg,
                        color = Color(0xFF22C55E),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium
                    )
                }

                quickFetch.videoInfo?.let { info ->
                    val allVideos = listOf(info.copy(alternatives = emptyList())) + info.alternatives
                    val selected = remember(info) { mutableIntStateOf(0) }
                    val activeInfo = allVideos[selected.intValue.coerceIn(0, allVideos.lastIndex)]
                    Text(
                        text = info.title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (allVideos.size > 1) {
                        Text(
                            text = "${allVideos.size} videos found - pick the one you want:",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            allVideos.forEachIndexed { i, v ->
                                FilterChip(
                                    selected = i == selected.intValue,
                                    onClick = { selected.intValue = i },
                                    label = { Text(describeVideo(i, v)) }
                                )
                            }
                        }
                    } else {
                        Text(
                            text = describeVideo(0, activeInfo),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = "Tap any resolution to download in background:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        activeInfo.qualities.forEach { option ->
                            AssistChip(
                                onClick = { onEnqueueQuality(activeInfo, option) },
                                label = { Text(option.label) }
                            )
                        }
                    }
                }
            }
        }

        PermissionCard(
            icon = Icons.Default.Layers,
            title = "Display Over Other Apps",
            description = "Shows the draggable floating bubble on top of other apps.",
            granted = permissions.overlayGranted,
            actionLabel = "Allow",
            onAction = { showOverlayPopup = true }
        )

        PermissionCard(
            icon = Icons.Default.Notifications,
            title = "Notifications & Background Sync",
            description = "Popup permission for background download progress and overlay status.",
            granted = permissions.notificationsGranted,
            actionLabel = "Popup",
            onAction = onRequestRuntimePermissions
        )

        PermissionCard(
            icon = Icons.Default.VideoLibrary,
            title = "Save to Movies/Snagly",
            description = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                "Ready automatically via Android MediaStore (no extra folder permission needed)."
            } else {
                "Storage permission popup for saving videos on Android 8–9."
            },
            granted = permissions.mediaStorageGranted,
            actionLabel = "Popup",
            onAction = onRequestRuntimePermissions
        )

        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = if (overlayRunning) "Floating Bubble Active" else "Floating Bubble Ready",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Tip: Copy a video page link or use Chrome's Share -> Snagly to auto-fill and start background detection right inside the floating bubble.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(14.dp))
                Button(
                    onClick = {
                        if (!permissions.overlayGranted) {
                            showOverlayPopup = true
                        } else {
                            onToggleOverlayService(!overlayRunning)
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (overlayRunning) Color(0xFFDC2626) else MaterialTheme.colorScheme.primary
                    )
                ) {
                    Text(
                        text = when {
                            !permissions.overlayGranted -> "Enable Floating Bubble Permission"
                            overlayRunning -> "Stop Floating Bubble"
                            else -> "Launch Floating Bubble"
                        },
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
private fun PermissionCard(
    icon: ImageVector,
    title: String,
    description: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit
) {
    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (granted) Color(0xFF22C55E) else MaterialTheme.colorScheme.primary
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (granted) {
                Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = "Granted",
                    tint = Color(0xFF22C55E)
                )
            } else {
                OutlinedButton(onClick = onAction) {
                    Text(text = actionLabel)
                }
            }
        }
    }
}
