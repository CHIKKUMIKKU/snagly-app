package com.snagly.app.domain

import java.net.URI
import kotlin.math.roundToInt

/**
 * Port of Snagly Chrome extension's Detect.probeDims, Detect.probeDur, and Detect.inferRes.
 * Reads MP4 moov/trak/tkhd & mvhd boxes or WebM EBML dimensions directly from prefix/suffix bytes.
 */
object Mp4BoxProbe {

    data class Dims(val width: Int, val height: Int)

    private val standardTiers = listOf(4320, 2160, 1440, 1080, 720, 480, 360, 240, 144)

    fun snapTier(height: Int): Int {
        if (height <= 0) return 0
        return standardTiers.firstOrNull { height >= (it * 0.94f).roundToInt() } ?: height
    }

    /** Last-resort resolution estimate for HLS variants that publish BANDWIDTH but no RESOLUTION. */
    fun tierFromBandwidth(bps: Long): Int = when {
        bps <= 0L -> 0
        bps >= 14_000_000L -> 2160
        bps >= 8_000_000L -> 1440
        bps >= 3_600_000L -> 1080
        bps >= 1_900_000L -> 720
        bps >= 900_000L -> 480
        bps >= 450_000L -> 360
        else -> 240
    }

    fun labelForHeight(height: Int): String {
        val snapped = snapTier(height)
        return when {
            snapped >= 4000 -> "8K"
            snapped >= 2050 -> "4K"
            snapped > 0 -> "${snapped}p"
            else -> "HD"
        }
    }

    fun inferResFromText(url: String?, hintLabel: String? = null): Int {
        fun scan(s: String): Int {
            if (s.isBlank()) return 0
            val lower = s.lowercase()
            Regex("""(?:^|[^0-9])(2160|1440|1080|720|480|360|240|144)p?(?:$|[^0-9])""")
                .find(lower)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }

            return when {
                Regex("""(?:3840|4096)x2160""").containsMatchIn(lower) -> 2160
                lower.contains("2560x1440") -> 1440
                lower.contains("1920x1080") -> 1080
                lower.contains("1280x720") -> 720
                lower.contains("854x480") || lower.contains("720x480") -> 480
                lower.contains("640x360") -> 360
                Regex("""(?:^|[^a-z])(4k|uhd)(?:$|[^a-z])""").containsMatchIn(lower) -> 2160
                Regex("""(?:^|[^a-z])(2k|qhd)(?:$|[^a-z])""").containsMatchIn(lower) -> 1440
                Regex("""(?:^|[^a-z])fhd(?:$|[^a-z])""").containsMatchIn(lower) -> 1080
                Regex("""(?:^|[^a-z])hd(?:$|[^a-z])""").containsMatchIn(lower) -> 720
                Regex("""(?:^|[^a-z])sd(?:$|[^a-z])""").containsMatchIn(lower) -> 480
                else -> 0
            }
        }

        val hintHit = scan(hintLabel.orEmpty())
        if (hintHit > 0) return hintHit

        val parsed = runCatching {
            val u = URI(url.orEmpty())
            (u.path.orEmpty() + " " + u.query.orEmpty())
        }.getOrDefault(url.orEmpty())
        return scan(parsed)
    }

    fun probeDims(bytes: ByteArray, ext: String = "mp4"): Dims? {
        if (bytes.size < 16) return null
        val lowerExt = ext.lowercase()

        // WebM / MKV EBML header (0x1A 0x45 0xDF 0xA3)
        if (u8(bytes, 0) == 0x1A && u8(bytes, 1) == 0x45 && u8(bytes, 2) == 0xDF && u8(bytes, 3) == 0xA3) {
            val limit = minOf(bytes.size, 4096)
            for (i in 0 until limit - 8) {
                if (u8(bytes, i) == 0xB0 && u8(bytes, i + 1) == 0x82 &&
                    u8(bytes, i + 4) == 0xBA && u8(bytes, i + 5) == 0x82
                ) {
                    val w = (u8(bytes, i + 2) shl 8) or u8(bytes, i + 3)
                    val h = (u8(bytes, i + 6) shl 8) or u8(bytes, i + 7)
                    if (w in 64..8192 && h in 64..4320) return Dims(w, h)
                }
            }
            return null
        }

        val isIsoBmff = lowerExt in setOf("mp4", "m4v", "mov", "3gp", "m4a") || tag(bytes, 4) == "ftyp"
        if (!isIsoBmff) return null

        var best: Dims? = null

        fun parseTkhd(payloadStart: Int) {
            if (payloadStart >= bytes.size) return
            val version = u8(bytes, payloadStart)
            if (version != 0 && version != 1) return
            val offset = payloadStart + if (version == 1) 88 else 76
            if (offset + 8 <= bytes.size) {
                val w = (u32(bytes, offset) ushr 16).toInt()
                val h = (u32(bytes, offset + 4) ushr 16).toInt()
                if (w in 64..8192 && h in 64..4320) {
                    if (best == null || w.toLong() * h > best!!.width.toLong() * best!!.height) {
                        best = Dims(w, h)
                    }
                }
            }
        }

        fun walk(start: Int, end: Int, depth: Int) {
            var pos = start
            while (pos + 8 <= end && pos + 8 <= bytes.size) {
                var boxSize = u32(bytes, pos)
                var headerSize = 8
                val boxTag = tag(bytes, pos + 4)
                if (boxSize == 1L) {
                    if (pos + 16 > bytes.size) return
                    boxSize = (u32(bytes, pos + 8) shl 32) + u32(bytes, pos + 12)
                    headerSize = 16
                } else if (boxSize == 0L) {
                    boxSize = (end - pos).toLong()
                }
                if (boxSize < headerSize) return
                val boxEnd = minOf(pos + boxSize, end.toLong()).toInt()
                when (boxTag) {
                    "moov", "trak" -> if (depth < 3) walk(pos + headerSize, boxEnd, depth + 1)
                    "tkhd" -> parseTkhd(pos + headerSize)
                }
                pos = boxEnd
            }
        }

        walk(0, bytes.size, 0)

        if (best == null) {
            // Fallback scan for tkhd signature inside partial moov chunks
            for (i in 4..bytes.size - 92) {
                if (u8(bytes, i) == 116 && u8(bytes, i + 1) == 107 &&
                    u8(bytes, i + 2) == 104 && u8(bytes, i + 3) == 100
                ) {
                    val size = u32(bytes, i - 4)
                    if (size == 92L || size == 104L) {
                        parseTkhd(i + 4)
                    }
                }
            }
        }
        return best
    }

    fun probeDurationSec(bytes: ByteArray, ext: String = "mp4"): Long {
        if (bytes.size < 28) return 0L
        val lowerExt = ext.lowercase()
        val isIsoBmff = lowerExt in setOf("mp4", "m4v", "mov", "3gp", "m4a") || tag(bytes, 4) == "ftyp"
        if (!isIsoBmff) return 0L

        fun walk(start: Int, end: Int, depth: Int): Long {
            var pos = start
            while (pos + 8 <= end && pos + 8 <= bytes.size) {
                var boxSize = u32(bytes, pos)
                var headerSize = 8
                val boxTag = tag(bytes, pos + 4)
                if (boxSize == 1L) {
                    if (pos + 16 > bytes.size) return 0L
                    boxSize = (u32(bytes, pos + 8) shl 32) + u32(bytes, pos + 12)
                    headerSize = 16
                } else if (boxSize == 0L) {
                    boxSize = (end - pos).toLong()
                }
                if (boxSize < headerSize) return 0L
                val boxEnd = minOf(pos + boxSize, end.toLong()).toInt()
                if (boxTag == "moov" && depth < 2) {
                    val found = walk(pos + headerSize, boxEnd, depth + 1)
                    if (found > 0L) return found
                } else if (boxTag == "mvhd") {
                    val s = pos + headerSize
                    if (s < bytes.size) {
                        val version = u8(bytes, s)
                        if (version == 1 && s + 32 <= bytes.size) {
                            val timescale = u32(bytes, s + 20)
                            val dur = (u32(bytes, s + 24) shl 32) + u32(bytes, s + 28)
                            if (timescale > 0 && dur > 0) return dur / timescale
                        } else if (version == 0 && s + 20 <= bytes.size) {
                            val timescale = u32(bytes, s + 12)
                            val dur = u32(bytes, s + 16)
                            if (timescale > 0 && dur > 0) return dur / timescale
                        }
                    }
                }
                pos = boxEnd
            }
            return 0L
        }

        return walk(0, bytes.size, 0)
    }

    private fun u8(bytes: ByteArray, index: Int): Int = bytes[index].toInt() and 0xFF

    private fun u32(bytes: ByteArray, index: Int): Long =
        ((bytes[index].toLong() and 0xFF) shl 24) or
            ((bytes[index + 1].toLong() and 0xFF) shl 16) or
            ((bytes[index + 2].toLong() and 0xFF) shl 8) or
            (bytes[index + 3].toLong() and 0xFF)

    private fun tag(bytes: ByteArray, index: Int): String =
        if (index + 4 <= bytes.size) {
            String(bytes, index, 4, Charsets.US_ASCII)
        } else ""
}
