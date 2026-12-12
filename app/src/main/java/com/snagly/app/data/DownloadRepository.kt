package com.snagly.app.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.snagly.app.data.db.DownloadDao
import com.snagly.app.data.db.DownloadEntity
import com.snagly.app.domain.BlockedSites
import com.snagly.app.domain.DownloadStatus
import com.snagly.app.domain.TrimRange
import com.snagly.app.domain.VideoQualityOption
import com.snagly.app.worker.DownloadWorker
import kotlinx.coroutines.flow.Flow
import java.util.UUID

class DownloadRepository(
    private val context: Context,
    private val dao: DownloadDao
) {
    private val workManager = WorkManager.getInstance(context)

    val allDownloads: Flow<List<DownloadEntity>> = dao.observeAll()
    val activeQueue: Flow<List<DownloadEntity>> = dao.observeActiveQueue()
    val completedDownloads: Flow<List<DownloadEntity>> = dao.observeCompleted()

    /**
     * Immediately enqueues a concurrent WorkManager download job for the tapped resolution chip,
     * preserving exact Referer, Origin, User-Agent, Cookie, and paired Audio track URLs.
     */
    suspend fun enqueueDownload(
        title: String,
        sourceUrl: String,
        thumbnailUrl: String?,
        quality: VideoQualityOption,
        trimRange: TrimRange? = null
    ): Result<String> {
        val safety = BlockedSites.evaluate(sourceUrl, quality.streamUrl)
        if (safety.blocked) {
            return Result.failure(IllegalStateException(safety.reason ?: "Blocked domain or DRM stream."))
        }

        val id = "dl_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
        val entity = DownloadEntity(
            id = id,
            title = title,
            sourceUrl = sourceUrl,
            streamUrl = quality.streamUrl,
            thumbnailUrl = thumbnailUrl,
            qualityLabel = quality.label,
            streamKind = quality.kind.name,
            status = DownloadStatus.QUEUED.name,
            progress = 0,
            totalBytes = quality.estimatedBytes,
            trimStartSec = trimRange?.startSec,
            trimEndSec = trimRange?.endSec,
            referer = quality.referer ?: sourceUrl,
            origin = quality.origin,
            userAgent = quality.userAgent,
            cookies = quality.cookies,
            audioUrl = quality.audioUrl
        )
        dao.upsert(entity)
        enqueueWorker(id)
        return Result.success(id)
    }

    suspend fun pauseDownload(id: String) {
        workManager.cancelUniqueWork(workName(id))
        dao.updateStatus(id, DownloadStatus.PAUSED.name)
    }

    suspend fun resumeDownload(id: String) {
        val existing = dao.getById(id) ?: return
        if (existing.status == DownloadStatus.COMPLETED.name) return
        dao.updateStatus(id, DownloadStatus.QUEUED.name, error = null)
        enqueueWorker(id)
    }

    suspend fun cancelDownload(id: String) {
        workManager.cancelUniqueWork(workName(id))
        dao.updateStatus(id, DownloadStatus.CANCELLED.name)
    }

    suspend fun removeDownload(id: String) {
        workManager.cancelUniqueWork(workName(id))
        dao.deleteById(id)
    }

    private fun enqueueWorker(downloadId: String) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val request = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(workDataOf(DownloadWorker.KEY_DOWNLOAD_ID to downloadId))
            .setConstraints(constraints)
            .addTag("snagly_bulk_download")
            .build()

        workManager.enqueueUniqueWork(
            workName(downloadId),
            ExistingWorkPolicy.REPLACE,
            request
        )
    }

    private fun workName(id: String) = "snagly_job_$id"
}
