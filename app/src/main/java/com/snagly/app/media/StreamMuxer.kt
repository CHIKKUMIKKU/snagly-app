package com.snagly.app.media

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * Lossless Android native MediaExtractor + MediaMuxer helper:
 * - Remuxes MPEG-TS (.ts) / fragmented MP4 HLS captures into standard playable MP4
 * - Merges separate video + audio streams (HLS EXT-X-MEDIA audio, DASH video+audio) into one MP4
 * - Extracts clean audio-only (.m4a) tracks from MP4 / TS streams
 */
object StreamMuxer {

    private const val BUFFER_BYTES = 1024 * 1024

    fun remuxSingleToMp4(inputFile: File, outputFile: File): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            extractor.setDataSource(inputFile.absolutePath)
            val trackMap = mutableMapOf<Int, Int>()
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    val outIdx = muxer.addTrack(fmt)
                    trackMap[i] = outIdx
                    extractor.selectTrack(i)
                }
            }
            if (trackMap.isEmpty()) return false

            muxer.start()
            val buf = ByteBuffer.allocate(BUFFER_BYTES)
            val info = MediaCodec.BufferInfo()
            val lastPtsByTrack = HashMap<Int, Long>()
            while (true) {
                info.offset = 0
                val size = extractor.readSampleData(buf, 0)
                if (size < 0) break
                val srcTrack = extractor.sampleTrackIndex
                val dstTrack = trackMap[srcTrack]
                if (dstTrack != null) {
                    val prev = lastPtsByTrack[dstTrack] ?: -1L
                    var pts = extractor.sampleTime.coerceAtLeast(0L)
                    if (pts <= prev) pts = prev + 1L
                    lastPtsByTrack[dstTrack] = pts
                    info.size = size
                    info.presentationTimeUs = pts
                    info.flags = mapFlags(extractor.sampleFlags)
                    muxer.writeSampleData(dstTrack, buf, info)
                }
                extractor.advance()
            }
            muxer.stop()
            outputFile.exists() && outputFile.length() > 0L
        } catch (_: Throwable) {
            runCatching { outputFile.delete() }
            false
        } finally {
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    fun mergeVideoAndAudio(videoFile: File, audioFile: File, outputFile: File): Boolean {
        val vExt = MediaExtractor()
        val aExt = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            vExt.setDataSource(videoFile.absolutePath)
            aExt.setDataSource(audioFile.absolutePath)

            var vSrc = -1
            for (i in 0 until vExt.trackCount) {
                val mime = vExt.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) {
                    vSrc = i
                    break
                }
            }

            var aSrc = -1
            for (i in 0 until aExt.trackCount) {
                val mime = aExt.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    aSrc = i
                    break
                }
            }

            if (vSrc < 0 && aSrc < 0) return false
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val vDst = if (vSrc >= 0) {
                vExt.selectTrack(vSrc)
                muxer.addTrack(vExt.getTrackFormat(vSrc))
            } else -1

            val aDst = if (aSrc >= 0) {
                aExt.selectTrack(aSrc)
                muxer.addTrack(aExt.getTrackFormat(aSrc))
            } else -1

            muxer.start()
            val buf = ByteBuffer.allocate(BUFFER_BYTES)
            val info = MediaCodec.BufferInfo()

            if (vDst >= 0) {
                copyExtractorSamples(vExt, muxer, vDst, buf, info)
            }
            if (aDst >= 0) {
                copyExtractorSamples(aExt, muxer, aDst, buf, info)
            }

            muxer.stop()
            outputFile.exists() && outputFile.length() > 0L
        } catch (_: Throwable) {
            runCatching { outputFile.delete() }
            false
        } finally {
            runCatching { muxer?.release() }
            runCatching { vExt.release() }
            runCatching { aExt.release() }
        }
    }

    fun extractAudioToM4a(inputFile: File, outputFile: File): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            extractor.setDataSource(inputFile.absolutePath)
            var aSrc = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    aSrc = i
                    break
                }
            }
            if (aSrc < 0) return false

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            extractor.selectTrack(aSrc)
            val aDst = muxer.addTrack(extractor.getTrackFormat(aSrc))
            muxer.start()

            val buf = ByteBuffer.allocate(BUFFER_BYTES)
            val info = MediaCodec.BufferInfo()
            copyExtractorSamples(extractor, muxer, aDst, buf, info)
            muxer.stop()
            outputFile.exists() && outputFile.length() > 0L
        } catch (_: Throwable) {
            runCatching { outputFile.delete() }
            false
        } finally {
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun copyExtractorSamples(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        dstTrack: Int,
        buf: ByteBuffer,
        info: MediaCodec.BufferInfo
    ) {
        var lastPts = -1L
        while (true) {
            info.offset = 0
            val size = extractor.readSampleData(buf, 0)
            if (size < 0) break
            var pts = extractor.sampleTime.coerceAtLeast(0L)
            if (pts <= lastPts) pts = lastPts + 1L
            lastPts = pts
            info.size = size
            info.presentationTimeUs = pts
            info.flags = mapFlags(extractor.sampleFlags)
            muxer.writeSampleData(dstTrack, buf, info)
            extractor.advance()
        }
    }

    private fun mapFlags(sampleFlags: Int): Int {
        var flags = 0
        if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
            flags = flags or MediaCodec.BUFFER_FLAG_KEY_FRAME
        }
        return flags
    }
}
