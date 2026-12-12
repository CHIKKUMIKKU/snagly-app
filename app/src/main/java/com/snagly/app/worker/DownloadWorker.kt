package com.snagly.app.worker

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.media3.common.util.UnstableApi
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.snagly.app.R
import com.snagly.app.SnaglyApplication
import com.snagly.app.data.db.SnaglyDatabase
import com.snagly.app.domain.BlockedSites
import com.snagly.app.domain.DownloadStatus
import com.snagly.app.domain.HlsDashParser
import com.snagly.app.domain.MediaStreamKind
import com.snagly.app.media.VideoTrimmerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.abs

@OptIn(UnstableApi::class)
class DownloadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    private val dao = SnaglyDatabase.getInstance(appContext).downloadDao()
    private val trimmer = VideoTrimmerManager(appContext)
    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val downloadId = inputData.getString(KEY_DOWNLOAD_ID) ?: return@withContext Result.failure()
        val job = dao.getById(downloadId) ?: return@withContext Result.failure()

        val safety = BlockedSites.evaluate(job.sourceUrl, job.streamUrl)
        if (safety.blocked) {
            dao.updateStatus(downloadId, DownloadStatus.FAILED.name, safety.reason)
            return@withContext Result.failure()
        }

        val notifId = abs(downloadId.hashCode()) + 2000
        setForeground(createForegroundInfo(notifId, job.title, 0))

        val ext = if (job.streamKind == MediaStreamKind.AUDIO.name) "m4a" else "mp4"
        val partialFile = File(applicationContext.cacheDir, "part_$downloadId.$ext")

        try {
            dao.updateStatus(downloadId, DownloadStatus.DOWNLOADING.name, error = null)

            if (job.streamKind == MediaStreamKind.HLS.name) {
                downloadHlsSegments(downloadId, notifId, job.title, job.streamUrl, partialFile)
            } else {
                downloadDirectWithResume(downloadId, notifId, job.title, job.streamUrl, partialFile)
            }

            if (isStopped) {
                return@withContext Result.retry()
            }

            val finalUri: Uri = if (
                job.trimStartSec != null &&
                job.trimEndSec != null &&
                job.trimEndSec > job.trimStartSec
            ) {
                dao.updateStatus(downloadId, DownloadStatus.TRIMMING.name)
                setForeground(createForegroundInfo(notifId, "Trimming ${job.title}", 96))
                trimmer.trimVideoToMediaStore(
                    inputUri = Uri.fromFile(partialFile),
                    startMs = job.trimStartSec * 1000L,
                    endMs = job.trimEndSec * 1000L,
                    outputDisplayName = "${job.title}_${job.qualityLabel}_trimmed"
                )
            } else {
                val mime = if (job.streamKind == MediaStreamKind.AUDIO.name) "audio/mp4" else "video/mp4"
                trimmer.exportTempFileToMediaStore(
                    sourceFile = partialFile,
                    displayName = "${job.title}_${job.qualityLabel}",
                    mimeType = mime
                )
            }

            val finalBytes = partialFile.length()
            partialFile.delete()
            dao.markCompleted(downloadId, finalUri.toString(), finalBytes)
            Result.success()
        } catch (ex: Exception) {
            if (!isStopped) {
                dao.updateStatus(downloadId, DownloadStatus.FAILED.name, ex.message ?: "Download failed")
            }
            Result.failure()
        }
    }

    private suspend fun downloadDirectWithResume(
        downloadId: String,
        notifId: Int,
        title: String,
        streamUrl: String,
        targetFile: File
    ) {
        val existingBytes = if (targetFile.exists()) targetFile.length() else 0L
        val reqBuilder = Request.Builder().url(streamUrl)
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
        }

        client.newCall(reqBuilder.build()).execute().use { response ->
            val finalCheck = BlockedSites.evaluate(response.request.url.toString())
            if (finalCheck.blocked) {
                throw IllegalStateException(finalCheck.reason)
            }
            if (!response.isSuccessful && response.code != 206) {
                throw IllegalStateException("HTTP ${response.code}")
            }

            val append = response.code == 206 && existingBytes > 0L
            val contentLength = response.body?.contentLength() ?: -1L
            val totalBytes = if (append && contentLength > 0) existingBytes + contentLength else contentLength.coerceAtLeast(0L)
            var downloaded = if (append) existingBytes else 0L

            val bodyStream = response.body?.byteStream() ?: throw IllegalStateException("Empty body")
            FileOutputStream(targetFile, append).use { out ->
                val buffer = ByteArray(16 * 1024)
                var lastTickMs = System.currentTimeMillis()
                var bytesSinceTick = 0L

                while (!isStopped) {
                    val read = bodyStream.read(buffer)
                    if (read == -1) break
                    out.write(buffer, 0, read)
                    downloaded += read
                    bytesSinceTick += read

                    val now = System.currentTimeMillis()
                    val elapsedMs = now - lastTickMs
                    if (elapsedMs >= 450L) {
                        val speedBps = (bytesSinceTick * 1000L) / elapsedMs.coerceAtLeast(1L)
                        val progress = if (totalBytes > 0L) {
                            ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
                        } else {
                            0
                        }
                        dao.updateProgress(
                            id = downloadId,
                            status = DownloadStatus.DOWNLOADING.name,
                            progress = progress,
                            downloadedBytes = downloaded,
                            totalBytes = totalBytes,
                            speedBps = speedBps
                        )
                        setForeground(createForegroundInfo(notifId, title, progress))
                        lastTickMs = now
                        bytesSinceTick = 0L
                    }
                }
            }
        }
    }

    private suspend fun downloadHlsSegments(
        downloadId: String,
        notifId: Int,
        title: String,
        playlistUrl: String,
        targetFile: File
    ) {
        val playlistBody = client.newCall(Request.Builder().url(playlistUrl).build()).execute()
            .use { it.body?.string().orEmpty() }
        HlsDashParser.assertNoDrmInHls(playlistBody)

        val segments = playlistBody.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { HlsDashParser.resolveRelative(playlistUrl, it) }

        if (segments.isEmpty()) {
            throw IllegalStateException("No segments found in HLS playlist.")
        }

        var totalBytesWritten = 0L
        var lastTickMs = System.currentTimeMillis()
        var bytesSinceTick = 0L

        FileOutputStream(targetFile, false).use { out ->
            segments.forEachIndexed { index, segUrl ->
                if (isStopped) return
                client.newCall(Request.Builder().url(segUrl).build()).execute().use { segResp ->
                    if (!segResp.isSuccessful) {
                        throw IllegalStateException("Segment $index HTTP ${segResp.code}")
                    }
                    val bytes = segResp.body?.bytes() ?: ByteArray(0)
                    out.write(bytes)
                    totalBytesWritten += bytes.size
                    bytesSinceTick += bytes.size
                }

                val now = System.currentTimeMillis()
                val elapsedMs = now - lastTickMs
                val progress = (((index + 1) * 100f) / segments.size).toInt().coerceIn(0, 99)
                if (elapsedMs >= 400L || index == segments.lastIndex) {
                    val speedBps = (bytesSinceTick * 1000L) / elapsedMs.coerceAtLeast(1L)
                    dao.updateProgress(
                        id = downloadId,
                        status = DownloadStatus.DOWNLOADING.name,
                        progress = progress,
                        downloadedBytes = totalBytesWritten,
                        totalBytes = totalBytesWritten,
                        speedBps = speedBps
                    )
                    setForeground(createForegroundInfo(notifId, title, progress))
                    lastTickMs = now
                    bytesSinceTick = 0L
                }
            }
        }
    }

    private fun createForegroundInfo(notifId: Int, title: String, progress: Int): ForegroundInfo {
        val notification = NotificationCompat.Builder(applicationContext, SnaglyApplication.CHANNEL_DOWNLOADS)
            .setSmallIcon(R.drawable.ic_snagly_mark)
            .setContentTitle(title)
            .setContentText(if (progress > 0) "Downloading ($progress%)" else "Preparing download...")
            .setProgress(100, progress, progress == 0)
            .setOngoing(true)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notifId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notifId, notification)
        }
    }

    companion object {
        const val KEY_DOWNLOAD_ID = "download_id"
    }
}
