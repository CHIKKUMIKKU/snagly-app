package com.snagly.app.media

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * On-device start/end video trimmer powered by AndroidX Media3 Transformer.
 */
@OptIn(UnstableApi::class)
class VideoTrimmerManager(private val context: Context) {

    suspend fun trimVideoToMediaStore(
        inputUri: Uri,
        startMs: Long,
        endMs: Long,
        outputDisplayName: String,
        onProgress: (Int) -> Unit = {}
    ): Uri = withContext(Dispatchers.Main) {
        val safeEndMs = endMs.coerceAtLeast(startMs + 500L)
        val tempOutputFile = File(
            context.cacheDir,
            "trim_${System.currentTimeMillis()}.mp4"
        )

        val clippedItem = MediaItem.Builder()
            .setUri(inputUri)
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(startMs.coerceAtLeast(0L))
                    .setEndPositionMs(safeEndMs)
                    .build()
            )
            .build()

        val editedMediaItem = EditedMediaItem.Builder(clippedItem).build()

        suspendCancellableCoroutine { cont ->
            val mainHandler = Handler(Looper.getMainLooper())
            val progressHolder = ProgressHolder()
            var transformerRef: Transformer? = null

            val pollRunnable = object : Runnable {
                override fun run() {
                    val t = transformerRef ?: return
                    val state = t.getProgress(progressHolder)
                    if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                        onProgress(progressHolder.progress.coerceIn(0, 99))
                    }
                    mainHandler.postDelayed(this, 250L)
                }
            }

            val transformer = Transformer.Builder(context)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        mainHandler.removeCallbacks(pollRunnable)
                        onProgress(100)
                        if (cont.isActive) {
                            cont.resume(Unit)
                        }
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException
                    ) {
                        mainHandler.removeCallbacks(pollRunnable)
                        tempOutputFile.delete()
                        if (cont.isActive) {
                            cont.resumeWithException(exportException)
                        }
                    }
                })
                .build()

            transformerRef = transformer
            cont.invokeOnCancellation {
                mainHandler.removeCallbacks(pollRunnable)
                transformer.cancel()
                tempOutputFile.delete()
            }

            transformer.start(editedMediaItem, tempOutputFile.absolutePath)
            mainHandler.post(pollRunnable)
        }

        val exportedUri = exportTempFileToMediaStore(tempOutputFile, outputDisplayName)
        tempOutputFile.delete()
        exportedUri
    }

    suspend fun exportTempFileToMediaStore(
        sourceFile: File,
        displayName: String,
        mimeType: String = "video/mp4"
    ): Uri = withContext(Dispatchers.IO) {
        val safeName = displayName.replace(Regex("[^a-zA-Z0-9._ -]"), "_").ifBlank { "snagly_video" }
        val fileName = if (safeName.endsWith(".mp4", true) || safeName.endsWith(".m4a", true)) {
            safeName
        } else {
            val ext = if (mimeType.startsWith("audio/")) "m4a" else "mp4"
            "$safeName.$ext"
        }

        val collection = if (mimeType.startsWith("audio/")) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            }
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            }
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val dir = if (mimeType.startsWith("audio/")) {
                    Environment.DIRECTORY_MUSIC + "/Snagly"
                } else {
                    Environment.DIRECTORY_MOVIES + "/Snagly"
                }
                put(MediaStore.MediaColumns.RELATIVE_PATH, dir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }

        val resolver = context.contentResolver
        val destUri = resolver.insert(collection, values)
            ?: throw IllegalStateException("Unable to create MediaStore destination for $fileName")

        resolver.openOutputStream(destUri)?.use { out ->
            sourceFile.inputStream().use { input ->
                input.copyTo(out)
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(destUri, values, null, null)
        }
        destUri
    }
}
