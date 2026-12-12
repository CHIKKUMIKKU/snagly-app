package com.snagly.app.ui

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Home
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import com.snagly.app.ui.components.AdaptiveBannerAd
import com.snagly.app.ui.screens.DownloadsScreen
import com.snagly.app.ui.screens.HomePermissionsScreen
import com.snagly.app.ui.screens.TrimmerScreen
import com.snagly.app.ui.theme.SnaglyTheme
import com.snagly.app.util.PermissionsHelper
import com.snagly.app.viewmodel.MainViewModel
import com.snagly.app.viewmodel.TrimmerViewModel

@UnstableApi
class MainActivity : ComponentActivity() {

    private val mainViewModel: MainViewModel by viewModels()
    private val trimmerViewModel: TrimmerViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            SnaglyTheme {
                SnaglyMainApp(
                    mainViewModel = mainViewModel,
                    trimmerViewModel = trimmerViewModel
                )
            }
        }
    }
}

@UnstableApi
@Composable
private fun SnaglyMainApp(
    mainViewModel: MainViewModel,
    trimmerViewModel: TrimmerViewModel
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val permissions by mainViewModel.permissionStatus.collectAsStateWithLifecycle()
    val overlayRunning by mainViewModel.overlayRunning.collectAsStateWithLifecycle()
    val downloads by mainViewModel.allDownloads.collectAsStateWithLifecycle()
    val trimmerState by trimmerViewModel.uiState.collectAsStateWithLifecycle()

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }

    val runtimePermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        mainViewModel.refreshPermissions()
    }

    val overlaySettingsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        mainViewModel.refreshPermissions()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                mainViewModel.refreshPermissions()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        bottomBar = {
            Column {
                // Google AdMob Adaptive Banner pinned strictly inside MainActivity (never in overlay)
                AdaptiveBannerAd()

                NavigationBar {
                    NavigationBarItem(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        icon = { Icon(Icons.Default.Home, contentDescription = "Home") },
                        label = { Text("Home") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        icon = { Icon(Icons.Default.Download, contentDescription = "Downloads") },
                        label = { Text("Downloads") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        icon = { Icon(Icons.Default.ContentCut, contentDescription = "Trimmer") },
                        label = { Text("Trimmer") }
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (selectedTab) {
                0 -> HomePermissionsScreen(
                    permissions = permissions,
                    overlayRunning = overlayRunning,
                    onRequestOverlayPermission = {
                        overlaySettingsLauncher.launch(
                            PermissionsHelper.overlaySettingsIntent(context)
                        )
                    },
                    onRequestRuntimePermissions = {
                        runtimePermLauncher.launch(
                            PermissionsHelper.requiredRuntimePermissions()
                        )
                    },
                    onToggleOverlayService = { enable ->
                        if (enable) mainViewModel.startFloatingBubble()
                        else mainViewModel.stopFloatingBubble()
                    }
                )
                1 -> DownloadsScreen(
                    downloads = downloads,
                    onPause = mainViewModel::pauseDownload,
                    onResume = mainViewModel::resumeDownload,
                    onCancel = mainViewModel::cancelDownload,
                    onDelete = mainViewModel::deleteDownload,
                    onSendToTrimmer = { entity ->
                        entity.outputUri?.let { uriStr ->
                            trimmerViewModel.selectVideo(Uri.parse(uriStr), entity.title)
                            selectedTab = 2
                        }
                    }
                )
                2 -> TrimmerScreen(
                    state = trimmerState,
                    onPickVideo = trimmerViewModel::selectVideo,
                    onUpdateRange = trimmerViewModel::updateRange,
                    onStartTrim = trimmerViewModel::trimSelectedVideo
                )
            }
        }
    }
}
