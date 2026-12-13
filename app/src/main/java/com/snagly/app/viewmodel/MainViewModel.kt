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
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class QuickFetchUiState(
    val urlInput: String = "",
    val isLoading: Boolean = false,
    val stageText: String = "",
    val videoInfo: FetchedVideoInfo? = null,
    val error: String? = null,
    val queuedMessage: String? = null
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

    private var fetchJob: Job? = null

    fun refreshPermissions() {
        _permissionStatus.value = PermissionsHelper.checkStatus(app)
        _overlayRunning.value = FloatingOverlayService.isServiceRunning
    }

    fun startFloatingBubble(initialUrl: String? = null) {
        val cleanUrl = PermissionsHelper.extractFirstHttpUrl(initialUrl)
        val intent = Intent(app, FloatingOverlayService::class.java).apply {
            if (!cleanUrl.isNullOrBlank()) {
                action = FloatingOverlayService.ACTION_FETCH_URL
                putExtra(FloatingOverlayService.EXTRA_URL, cleanUrl)
            } else {
                action = FloatingOverlayService.ACTION_START
            }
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

    fun updateUrlInput(url: String) {
        _quickFetch.value = _quickFetch.value.copy(urlInput = url, error = null, queuedMessage = null)
    }

    fun handleIncomingSharedUrl(rawText: String?) {
        val extracted = PermissionsHelper.extractFirstHttpUrl(rawText) ?: return
        _quickFetch.value = _quickFetch.value.copy(urlInput = extracted, error = null, queuedMessage = null)
        fetchUrl(extracted)
        if (_overlayRunning.value && _permissionStatus.value.overlayGranted) {
            startFloatingBubble(extracted)
        }
    }

    fun fetchUrl(rawUrl: String) {
        val cleanUrl = PermissionsHelper.extractFirstHttpUrl(rawUrl) ?: rawUrl.trim()
        val safety = BlockedSites.evaluate(cleanUrl)
        if (safety.blocked) {
            _quickFetch.value = _quickFetch.value.copy(
                urlInput = cleanUrl,
                isLoading = false,
                stageText = "",
                videoInfo = null,
                error = safety.reason,
                queuedMessage = null
            )
            return
        }

        fetchJob?.cancel()
        _quickFetch.value = _quickFetch.value.copy(
            urlInput = cleanUrl,
            isLoading = true,
            stageText = "Detecting streams & resolutions in background...",
            error = null,
            queuedMessage = null
        )

        fetchJob = viewModelScope.launch {
            runCatching {
                app.extractor.fetchMetadata(cleanUrl) { stage ->
                    _quickFetch.value = _quickFetch.value.copy(stageText = stage)
                }
            }.onSuccess { info ->
                _quickFetch.value = QuickFetchUiState(
                    urlInput = info.pageUrl,
                    isLoading = false,
                    videoInfo = info
                )
            }.onFailure { err ->
                _quickFetch.value = QuickFetchUiState(
                    urlInput = cleanUrl,
                    isLoading = false,
                    error = err.message ?: "No downloadable video stream detected."
                )
            }
        }
    }

    suspend fun resolveBrowserStreams(
        pageUrl: String,
        titleHint: String?,
        thumbHint: String?,
        captured: List<com.snagly.app.data.BackgroundWebSniffer.SniffedStream>,
        players: List<com.snagly.app.domain.PlayerState>,
        onStage: ((String) -> Unit)? = null
    ): Result<FetchedVideoInfo> = runCatching {
        app.extractor.resolveCapturedStreams(
            pageUrl = pageUrl,
            titleHint = titleHint,
            thumbHint = thumbHint,
            captured = captured,
            players = players,
            onStage = onStage
        )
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
            ).onSuccess {
                _quickFetch.value = _quickFetch.value.copy(
                    queuedMessage = "Started ${option.label} download in background"
                )
            }.onFailure { err ->
                _quickFetch.value = _quickFetch.value.copy(
                    error = err.message ?: "Could not start download"
                )
            }
        }
    }

    fun pauseDownload(id: String) = viewModelScope.launch { app.repository.pauseDownload(id) }
    fun resumeDownload(id: String) = viewModelScope.launch { app.repository.resumeDownload(id) }
    fun cancelDownload(id: String) = viewModelScope.launch { app.repository.cancelDownload(id) }
    fun deleteDownload(id: String) = viewModelScope.launch { app.repository.removeDownload(id) }
}
