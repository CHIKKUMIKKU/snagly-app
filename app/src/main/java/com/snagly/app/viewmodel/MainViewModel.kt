package com.snagly.app.viewmodel

import android.app.Application
import android.content.Intent
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.snagly.app.SnaglyApplication
import com.snagly.app.data.db.DownloadEntity
import com.snagly.app.domain.BlockedSites
import com.snagly.app.domain.FetchedVideoInfo
import com.snagly.app.domain.TrimRange
import com.snagly.app.domain.VideoQualityOption
import com.snagly.app.service.FloatingOverlayService
import com.snagly.app.util.PermissionStatus
import com.snagly.app.util.PermissionsHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class QuickFetchUiState(
    val isLoading: Boolean = false,
    val videoInfo: FetchedVideoInfo? = null,
    val error: String? = null
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as SnaglyApplication

    private val _permissionStatus = MutableStateFlow(PermissionsHelper.checkStatus(app))
    val permissionStatus: StateFlow<PermissionStatus> = _permissionStatus.asStateFlow()

    private val _overlayRunning = MutableStateFlow(FloatingOverlayService.isServiceRunning)
    val overlayRunning: StateFlow<Boolean> = _overlayRunning.asStateFlow()

    private val _quickFetch = MutableStateFlow(QuickFetchUiState())
    val quickFetch: StateFlow<QuickFetchUiState> = _quickFetch.asStateFlow()

    val allDownloads: StateFlow<List<DownloadEntity>> = app.repository.allDownloads
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val completedDownloads: StateFlow<List<DownloadEntity>> = app.repository.completedDownloads
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun refreshPermissions() {
        _permissionStatus.value = PermissionsHelper.checkStatus(app)
        _overlayRunning.value = FloatingOverlayService.isServiceRunning
    }

    fun startFloatingBubble() {
        val intent = Intent(app, FloatingOverlayService::class.java).apply {
            action = FloatingOverlayService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            app.startForegroundService(intent)
        } else {
            app.startService(intent)
        }
        _overlayRunning.value = true
    }

    fun stopFloatingBubble() {
        val intent = Intent(app, FloatingOverlayService::class.java).apply {
            action = FloatingOverlayService.ACTION_STOP
        }
        app.startService(intent)
        _overlayRunning.value = false
    }

    fun fetchUrl(rawUrl: String) {
        val safety = BlockedSites.evaluate(rawUrl)
        if (safety.blocked) {
            _quickFetch.value = QuickFetchUiState(error = safety.reason)
            return
        }
        _quickFetch.value = QuickFetchUiState(isLoading = true)
        viewModelScope.launch {
            runCatching { app.extractor.fetchMetadata(rawUrl) }
                .onSuccess { info -> _quickFetch.value = QuickFetchUiState(videoInfo = info) }
                .onFailure { err -> _quickFetch.value = QuickFetchUiState(error = err.message) }
        }
    }

    fun enqueueQuality(
        info: FetchedVideoInfo,
        option: VideoQualityOption,
        trimRange: TrimRange? = null
    ) {
        viewModelScope.launch {
            app.repository.enqueueDownload(
                title = info.title,
                sourceUrl = info.pageUrl,
                thumbnailUrl = info.thumbnailUrl,
                quality = option,
                trimRange = trimRange
            )
        }
    }

    fun pauseDownload(id: String) = viewModelScope.launch { app.repository.pauseDownload(id) }
    fun resumeDownload(id: String) = viewModelScope.launch { app.repository.resumeDownload(id) }
    fun cancelDownload(id: String) = viewModelScope.launch { app.repository.cancelDownload(id) }
    fun deleteDownload(id: String) = viewModelScope.launch { app.repository.removeDownload(id) }
}
