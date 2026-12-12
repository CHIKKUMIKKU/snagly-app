package com.snagly.app.viewmodel

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import com.snagly.app.media.VideoTrimmerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class TrimmerUiState(
    val selectedUri: Uri? = null,
    val selectedTitle: String = "No video selected",
    val startSec: Long = 0L,
    val endSec: Long = 15L,
    val isTrimming: Boolean = false,
    val progress: Int = 0,
    val exportedUri: Uri? = null,
    val error: String? = null
)

@OptIn(UnstableApi::class)
class TrimmerViewModel(application: Application) : AndroidViewModel(application) {

    private val trimmer = VideoTrimmerManager(application)

    private val _uiState = MutableStateFlow(TrimmerUiState())
    val uiState: StateFlow<TrimmerUiState> = _uiState.asStateFlow()

    fun selectVideo(uri: Uri, title: String) {
        _uiState.value = _uiState.value.copy(
            selectedUri = uri,
            selectedTitle = title,
            exportedUri = null,
            error = null
        )
    }

    fun updateRange(startSec: Long, endSec: Long) {
        _uiState.value = _uiState.value.copy(
            startSec = startSec.coerceAtLeast(0L),
            endSec = endSec.coerceAtLeast(startSec + 1L)
        )
    }

    fun trimSelectedVideo() {
        val current = _uiState.value
        val uri = current.selectedUri ?: return
        _uiState.value = current.copy(isTrimming = true, progress = 0, error = null, exportedUri = null)

        viewModelScope.launch {
            runCatching {
                trimmer.trimVideoToMediaStore(
                    inputUri = uri,
                    startMs = current.startSec * 1000L,
                    endMs = current.endSec * 1000L,
                    outputDisplayName = "${current.selectedTitle}_trimmed",
                    onProgress = { pct ->
                        _uiState.value = _uiState.value.copy(progress = pct)
                    }
                )
            }.onSuccess { outUri ->
                _uiState.value = _uiState.value.copy(
                    isTrimming = false,
                    progress = 100,
                    exportedUri = outUri
                )
            }.onFailure { err ->
                _uiState.value = _uiState.value.copy(
                    isTrimming = false,
                    error = err.message ?: "Media3 trimming failed"
                )
            }
        }
    }
}
