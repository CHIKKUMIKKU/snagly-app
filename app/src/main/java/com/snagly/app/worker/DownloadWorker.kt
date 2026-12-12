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
import com.snagly.app.data.BackgroundWebSniffer
import com.snagly.app.data.db.DownloadEntity
import com.snagly.app.data.db.SnaglyDatabase
import com.snagly.app.domain.BlockedSites
import com.snagly.app.domain.DownloadStatus
import com.snagly.app.domain.HlsDashParser
import com.snagly.app.domain.MediaStreamKind
import com.snagly.app.media.StreamMuxer
import com.snagly.app.media.VideoTrimmerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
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
        .followSslRedirects(true)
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

        val isAudioJob = job.streamKind == MediaStreamKind.AUDIO.name
        val finalExt = if (isAudioJob) "m4a" else "mp4"
        val rawFile = File(applicationContext.cacheDir, "raw_$downloadId.tmp")
        val rawAudioFile = File(applicationContext.cacheDir, "aud_$downloadId.tmp")
        val muxedFile = File(applicationContext.cacheDir, "part_$downloadId.$finalExt")

        try {
            dao.updateStatus(downloadId, DownloadStatus.DOWNLOADING.name, error = null)

            val readyMediaFile: File = when (job.streamKind) {
                MediaStreamKind.HLS.name -> {
                    downloadHlsAndMux(job, notifId, rawFile, rawAudioFile, muxedFile)
                }
                MediaStreamKind.DASH.name -> {
                    downloadDashAndMux(job, notifId, rawFile, rawAudioFile, muxedFile, audioOnly = false)
                }
                MediaStreamKind.AUDIO.name -> {
                    downloadAudioTrack(job, notifId, rawFile, rawAudioFile, muxedFile)
                }
                else -> {
                    downloadDirectWithResume(job, notifId, muxedFile)
                    muxedFile
                }
            }

            if (isStopped) {
                return@withContext Result.retry()
            }

            val finalUri: Uri = if (
                !isAudioJob &&
                job.trimStartSec != null &&
                job.trimEndSec != null &&
                job.trimEndSec > job.trimStartSec
            ) {
                dao.updateStatus(downloadId, DownloadStatus.TRIMMING.name)
                setForeground(createForegroundInfo(notifId, "Trimming ${job.title}", 96))
                trimmer.trimVideoToMediaStore(
                    inputUri = Uri.fromFile(readyMediaFile),
                    startMs = job.trimStartSec * 1000L,
                    endMs = job.trimEndSec * 1000L,
                    outputDisplayName = "${job.title}_${job.qualityLabel}_trimmed"
                )
            } else {
                val mime = if (isAudioJob) "audio/mp4" else "video/mp4"
                trimmer.exportTempFileToMediaStore(
                    sourceFile = readyMediaFile,
                    displayName = "${job.title}_${job.qualityLabel}",
                    mimeType = mime
                )
            }

            val finalBytes = readyMediaFile.length()
            rawFile.delete()
            rawAudioFile.delete()
            muxedFile.delete()
            dao.markCompleted(downloadId, finalUri.toString(), finalBytes)
            Result.success()
        } catch (ex: Exception) {
            rawFile.delete()
            rawAudioFile.delete()
            if (!isStopped) {
                muxedFile.delete()
                dao.updateStatus(downloadId, DownloadStatus.FAILED.name, ex.message ?: "Download failed")
            }
            Result.failure()
        }
    }

    private suspend fun downloadHlsAndMux(
        job: DownloadEntity,
        notifId: Int,
        rawVideoFile: File,
        rawAudioFile: File,
        muxedOutput: File
    ): File {
        downloadHlsPlaylistToFile(job, job.streamUrl, rawVideoFile, notifId, 0, 90)

        val hasSeparateAudio = !job.audioUrl.isNullOrBlank() && job.audioUrl != job.streamUrl
        if (hasSeparateAudio && !isStopped) {
            downloadHlsPlaylistToFile(job, job.audioUrl!!, rawAudioFile, notifId, 90, 96)
            if (StreamMuxer.mergeVideoAndAudio(rawVideoFile, rawAudioFile, muxedOutput)) {
                return muxedOutput
            }
        }

        // Convert raw MPEG-TS / fMP4 stream into valid playable MP4
        if (StreamMuxer.remuxSingleToMp4(rawVideoFile, muxedOutput)) {
            return muxedOutput
        }

        rawVideoFile.copyTo(muxedOutput, overwrite = true)
        return muxedOutput
    }

    private suspend fun downloadDashAndMux(
        job: DownloadEntity,
        notifId: Int,
        rawVideoFile: File,
        rawAudioFile: File,
        muxedOutput: File,
        audioOnly: Boolean
    ): File {
        val mpdXml = fetchText(job, job.streamUrl)
        val height = Regex("""(\d{3,4})""").find(job.qualityLabel)?.groupValues?.get(1)?.toIntOrNull() ?: 720
        val plan = HlsDashParser.extractDashPlan(job.streamUrl, mpdXml, height)
        if (plan.isLive) throw IllegalStateException("Live DASH streams are not supported.")

        if (audioOnly && plan.audioSegments.isNotEmpty()) {
            downloadDashTrack(job, plan.audioInitUrl, plan.audioInitRange, plan.audioSegments, rawAudioFile, notifId, 0, 95)
            if (StreamMuxer.extractAudioToM4a(rawAudioFile, muxedOutput)) {
                return muxedOutput
            }
            rawAudioFile.copyTo(muxedOutput, overwrite = true)
            return muxedOutput
        }

        if (plan.videoSegments.isEmpty()) {
            throw IllegalStateException("No downloadable DASH segments found.")
        }

        val hasAudio = plan.audioSegments.isNotEmpty()
        downloadDashTrack(
            job, plan.videoInitUrl, plan.videoInitRange, plan.videoSegments,
            rawVideoFile, notifId, 0, if (hasAudio) 80 else 95
        )
        if (hasAudio && !isStopped) {
            downloadDashTrack(
                job, plan.audioInitUrl, plan.audioInitRange, plan.audioSegments,
                rawAudioFile, notifId, 80, 96
            )
            if (StreamMuxer.mergeVideoAndAudio(rawVideoFile, rawAudioFile, muxedOutput)) {
                return muxedOutput
            }
        }

        if (StreamMuxer.remuxSingleToMp4(rawVideoFile, muxedOutput)) {
            return muxedOutput
        }
        rawVideoFile.copyTo(muxedOutput, overwrite = true)
        return muxedOutput
    }

    private suspend fun downloadAudioTrack(
        job: DownloadEntity,
        notifId: Int,
        rawFile: File,
        rawAudioFile: File,
        muxedOutput: File
    ): File {
        val urlLower = job.streamUrl.substringBefore('?').lowercase()
        val isHls = urlLower.endsWith(".m3u8") || job.streamUrl.contains(".m3u8", true)
        val isDash = urlLower.endsWith(".mpd") || job.streamUrl.contains(".mpd", true)

        return when {
            isDash -> downloadDashAndMux(job, notifId, rawFile, rawAudioFile, muxedOutput, audioOnly = true)
            isHls -> {
                downloadHlsPlaylistToFile(job, job.streamUrl, rawFile, notifId, 0, 92)
                if (StreamMuxer.extractAudioToM4a(rawFile, muxedOutput)) muxedOutput
                else if (StreamMuxer.remuxSingleToMp4(rawFile, muxedOutput)) muxedOutput
                else {
                    rawFile.copyTo(muxedOutput, overwrite = true)
                    muxedOutput
                }
            }
            else -> {
                downloadDirectWithResume(job, notifId, rawFile)
                if (StreamMuxer.extractAudioToM4a(rawFile, muxedOutput)) muxedOutput
                else {
                    rawFile.copyTo(muxedOutput, overwrite = true)
                    muxedOutput
                }
            }
        }
    }

    private suspend fun downloadHlsPlaylistToFile(
        job: DownloadEntity,
        playlistUrl: String,
        targetFile: File,
        notifId: Int,
        progressBase: Int,
        progressCeiling: Int
    ) {
        var resolvedUrl = playlistUrl
        var playlistBody = fetchText(job, resolvedUrl)

        // If URL turned out to be a master playlist, select highest variant
        if (HlsDashParser.isHlsMaster(playlistBody)) {
            val master = HlsDashParser.parseHlsMasterOrMedia(resolvedUrl, playlistBody, job.title)
            val top = master.qualities.firstOrNull { !it.isAudioOnly } ?: master.qualities.first()
            resolvedUrl = top.streamUrl
            playlistBody = fetchText(job, resolvedUrl)
        }

        val plan = HlsDashParser.parseHlsMediaPlaylist(resolvedUrl, playlistBody, stripAds = true)
        if (plan.segments.isEmpty()) {
            throw IllegalStateException("No segments found in HLS playlist.")
        }

        val keyCache = ConcurrentHashMap<String, ByteArray>()
        val segDir = File(applicationContext.cacheDir, "segs_${job.id}_${System.nanoTime()}").apply { mkdirs() }
        val completedCount = AtomicInteger(0)
        val totalBytes = AtomicLong(0L)
        val lastTickMs = AtomicLong(System.currentTimeMillis())
        val bytesSinceTick = AtomicLong(0L)

        try {
            // 1. Download EXT-X-MAP init segment if present (fMP4 HLS)
            val firstMapUrl = plan.segments.firstOrNull { it.mapUrl != null }
            val initBytes: ByteArray? = if (firstMapUrl?.mapUrl != null) {
                fetchBytesWithRetry(
                    job = job,
                    url = firstMapUrl.mapUrl,
                    rangeStart = firstMapUrl.mapRangeStart,
                    rangeEnd = firstMapUrl.mapRangeEnd
                )
            } else null

            // 2. Concurrent segment download (up to 4 parallel connections)
            val sem = Semaphore(4)
            coroutineScope {
                plan.segments.mapIndexed { index, seg ->
                    async(Dispatchers.IO) {
                        sem.withPermit {
                            if (isStopped) return@withPermit
                            var data = fetchBytesWithRetry(job, seg.url, seg.byteRangeStart, seg.byteRangeEnd)

                            if (seg.aesKeyUri != null) {
                                val keyBytes = keyCache[seg.aesKeyUri] ?: fetchBytesWithRetry(job, seg.aesKeyUri).also {
                                    keyCache[seg.aesKeyUri] = it
                                }
                                data = decryptAes128(data, keyBytes, seg.aesIvHex, seg.seq)
                            }

                            File(segDir, String.format("%06d.seg", index)).writeBytes(data)

                            val written = totalBytes.addAndGet(data.size.toLong())
                            bytesSinceTick.addAndGet(data.size.toLong())
                            val done = completedCount.incrementAndGet()

                            val now = System.currentTimeMillis()
                            val prevTick = lastTickMs.get()
                            if ((now - prevTick >= 400L || done == plan.segments.size) && lastTickMs.compareAndSet(prevTick, now)) {
                                val elapsed = (now - prevTick).coerceAtLeast(1L)
                                val deltaBytes = bytesSinceTick.getAndSet(0L)
                                val speedBps = (deltaBytes * 1000L) / elapsed
                                val ratio = done.toFloat() / plan.segments.size.toFloat()
                                val pct = (progressBase + ((progressCeiling - progressBase) * ratio)).toInt()
                                    .coerceIn(progressBase, progressCeiling)
                                dao.updateProgress(
                                    id = job.id,
                                    status = DownloadStatus.DOWNLOADING.name,
                                    progress = pct,
                                    downloadedBytes = written,
                                    totalBytes = written,
                                    speedBps = speedBps
                                )
                                setForeground(createForegroundInfo(notifId, job.title, pct))
                            }
                        }
                    }
                }.awaitAll()
            }

            if (isStopped) return

            // 3. Stitch ordered segments into targetFile
            FileOutputStream(targetFile, false).use { out ->
                if (initBytes != null && initBytes.isNotEmpty()) {
                    out.write(initBytes)
                }
                for (i in plan.segments.indices) {
                    val f = File(segDir, String.format("%06d.seg", i))
                    if (f.exists()) {
                        f.inputStream().use { it.copyTo(out) }
                        f.delete()
                    }
                }
            }
        } finally {
            segDir.deleteRecursively()
        }
    }

    private suspend fun downloadDashTrack(
        job: DownloadEntity,
        initUrl: String?,
        initRange: String?,
        segments: List<HlsDashParser.DashSegmentSpec>,
        targetFile: File,
        notifId: Int,
        progressBase: Int,
        progressCeiling: Int
    ) {
        val segDir = File(applicationContext.cacheDir, "dsegs_${job.id}_${System.nanoTime()}").apply { mkdirs() }
        val completedCount = AtomicInteger(0)
        val totalBytes = AtomicLong(0L)
        val sem = Semaphore(4)

        try {
            val initBytes = if (!initUrl.isNullOrBlank()) {
                val (s, e) = parseRangeString(initRange)
                fetchBytesWithRetry(job, initUrl, s, e)
            } else null

            coroutineScope {
                segments.mapIndexed { idx, seg ->
                    async(Dispatchers.IO) {
                        sem.withPermit {
                            if (isStopped) return@withPermit
                            val (s, e) = parseRangeString(seg.range)
                            val data = fetchBytesWithRetry(job, seg.url, s, e)
                            File(segDir, String.format("%06d.seg", idx)).writeBytes(data)

                            val done = completedCount.incrementAndGet()
                            val written = totalBytes.addAndGet(data.size.toLong())
                            if (done % 3 == 0 || done == segments.size) {
                                val pct = (progressBase + ((progressCeiling - progressBase) * (done.toFloat() / segments.size))).toInt()
                                dao.updateProgress(job.id, DownloadStatus.DOWNLOADING.name, pct, written, written, 0L)
                                setForeground(createForegroundInfo(notifId, job.title, pct))
                            }
                        }
                    }
                }.awaitAll()
            }

            FileOutputStream(targetFile, false).use { out ->
                if (initBytes != null) out.write(initBytes)
                for (i in segments.indices) {
                    val f = File(segDir, String.format("%06d.seg", i))
                    if (f.exists()) {
                        f.inputStream().use { it.copyTo(out) }
                        f.delete()
                    }
                }
            }
        } finally {
            segDir.deleteRecursively()
        }
    }

    private suspend fun downloadDirectWithResume(
        job: DownloadEntity,
        notifId: Int,
        targetFile: File
    ) {
        val existingBytes = if (targetFile.exists()) targetFile.length() else 0L
        val reqBuilder = buildAuthorizedRequest(job, job.streamUrl)
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
        }

        executeWithCookieFallback(job, reqBuilder.build()) { response ->
            val finalCheck = BlockedSites.evaluate(response.request.url.toString())
            if (finalCheck.blocked) throw IllegalStateException(finalCheck.reason)

            // Handle 416 Range Not Satisfiable if file was already complete
            if (response.code == 416 && existingBytes > 0L) return@executeWithCookieFallback

            if (!response.isSuccessful && response.code != 206) {
                throw IllegalStateException("Server returned HTTP ${response.code}")
            }

            val ct = response.header("Content-Type").orEmpty().lowercase()
            if (ct.contains("text/html") || ct.contains("application/json") || ct.startsWith("image/")) {
                throw IllegalStateException("Link expired or denied by server (received $ct instead of video).")
            }

            val append = response.code == 206 && existingBytes > 0L
            val contentLength = response.body?.contentLength() ?: -1L
            val totalBytes = if (append && contentLength > 0) existingBytes + contentLength else contentLength.coerceAtLeast(0L)
            var downloaded = if (append) existingBytes else 0L

            val bodyStream = response.body?.byteStream() ?: throw IllegalStateException("Empty response body")
            FileOutputStream(targetFile, append).use { out ->
                val buffer = ByteArray(32 * 1024)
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
                        } else 0
                        dao.updateProgress(
                            id = job.id,
                            status = DownloadStatus.DOWNLOADING.name,
                            progress = progress,
                            downloadedBytes = downloaded,
                            totalBytes = totalBytes,
                            speedBps = speedBps
                        )
                        setForeground(createForegroundInfo(notifId, job.title, progress))
                        lastTickMs = now
                        bytesSinceTick = 0L
                    }
                }
            }
        }
    }

    private fun fetchText(job: DownloadEntity, url: String): String {
        var text = ""
        val req = buildAuthorizedRequest(job, url).build()
        executeWithCookieFallback(job, req) { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Playlist HTTP ${resp.code}")
            text = resp.body?.string().orEmpty()
        }
        return text
    }

    private fun fetchBytesWithRetry(
        job: DownloadEntity,
        url: String,
        rangeStart: Long? = null,
        rangeEnd: Long? = null
    ): ByteArray {
        var lastError: Exception? = null
        repeat(4) { attempt ->
            if (isStopped) return ByteArray(0)
            try {
                val b = buildAuthorizedRequest(job, url)
                if (rangeStart != null && rangeEnd != null) {
                    b.header("Range", "bytes=$rangeStart-$rangeEnd")
                }
                var outBytes = ByteArray(0)
                executeWithCookieFallback(job, b.build()) { resp ->
                    if (!resp.isSuccessful && resp.code != 206) {
                        throw IllegalStateException("Segment HTTP ${resp.code}")
                    }
                    outBytes = resp.body?.bytes() ?: ByteArray(0)
                }
                return outBytes
            } catch (ex: Exception) {
                lastError = ex
                if (attempt < 3) Thread.sleep(350L * (attempt + 1))
            }
        }
        throw lastError ?: IllegalStateException("Segment download failed")
    }

    private fun buildAuthorizedRequest(job: DownloadEntity, url: String): Request.Builder {
        val b = Request.Builder().url(url)
            .header("User-Agent", job.userAgent ?: BackgroundWebSniffer.DEFAULT_USER_AGENT)
        if (!job.referer.isNullOrBlank()) b.header("Referer", job.referer)
        if (!job.origin.isNullOrBlank()) b.header("Origin", job.origin)
        if (!job.cookies.isNullOrBlank()) b.header("Cookie", job.cookies)
        return b
    }

    private inline fun executeWithCookieFallback(
        job: DownloadEntity,
        req: Request,
        block: (Response) -> Unit
    ) {
        client.newCall(req).execute().use { resp ->
            if ((resp.code == 401 || resp.code == 403) && !job.cookies.isNullOrBlank()) {
                resp.close()
                val noCookieReq = req.newBuilder().removeHeader("Cookie").build()
                client.newCall(noCookieReq).execute().use(block)
            } else {
                block(resp)
            }
        }
    }

    private fun decryptAes128(
        encrypted: ByteArray,
        keyBytes: ByteArray,
        ivHex: String?,
        seq: Long
    ): ByteArray {
        val iv = if (!ivHex.isNullOrBlank()) {
            val padded = ivHex.padStart(32, '0').takeLast(32)
            ByteArray(16) { i -> padded.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        } else {
            ByteBuffer.allocate(16).apply {
                putLong(0L)
                putLong(seq)
            }.array()
        }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(encrypted)
    }

    private fun parseRangeString(range: String?): Pair<Long?, Long?> {
        if (range.isNullOrBlank()) return null to null
        val parts = range.split("-")
        return parts.getOrNull(0)?.toLongOrNull() to parts.getOrNull(1)?.toLongOrNull()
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
