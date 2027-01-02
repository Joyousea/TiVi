package com.example.dvr

import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Pure JVM helpers for HLS playlist parsing, MPEG-TS packet-boundary sync alignment,
 * reconnect backoff, format selection, MP4 remux track compatibility, monotonic PTS
 * stitching, safe filename sanitization, and human-friendly formatting.
 */
object StreamRecorderMath {
    const val TS_PACKET_SIZE = 188
    const val TS_SYNC_BYTE: Byte = 0x47
    const val MIN_FREE_BYTES_GUARD = 100L * 1024L * 1024L // 100 MB safety floor
    const val BALANCED_MAX_BANDWIDTH_BPS = 3_200_000L

    data class HlsSegment(
        val url: String,
        val sequence: Long,
        val durationSec: Double,
        val isDiscontinuity: Boolean = false
    )

    data class HlsMediaPlaylist(
        val mediaSequence: Long,
        val targetDurationSec: Double,
        val segments: List<HlsSegment>,
        val keyMethod: String = "",
        val keyUri: String = "",
        val keyIvHex: String = "",
        val isEndList: Boolean = false
    )

    private val BANDWIDTH_REGEX = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE)
    private val EXTINF_REGEX = Regex("""#EXTINF:([\d.]+)""", RegexOption.IGNORE_CASE)
    private val MEDIA_SEQ_REGEX = Regex("""#EXT-X-MEDIA-SEQUENCE:(\d+)""", RegexOption.IGNORE_CASE)
    private val TARGET_DUR_REGEX = Regex("""#EXT-X-TARGETDURATION:([\d.]+)""", RegexOption.IGNORE_CASE)
    private val KEY_METHOD_REGEX = Regex("""METHOD=([A-Z0-9-]+)""", RegexOption.IGNORE_CASE)
    private val KEY_URI_REGEX = Regex("""URI="([^"]+)"""", RegexOption.IGNORE_CASE)
    private val KEY_IV_REGEX = Regex("""IV=0x([0-9a-fA-F]+)""", RegexOption.IGNORE_CASE)
    private val ILLEGAL_FILE_CHARS = Regex("""[\\/:*?"<>|\u0000-\u001F\u007F]+""")

    private val SUPPORTED_MP4_VIDEO_MIMES = setOf(
        "video/avc",
        "video/hevc",
        "video/mp4v-es",
        "video/3gpp",
        "video/av01"
    )

    private val SUPPORTED_MP4_AUDIO_MIMES = setOf(
        "audio/mp4a-latm",
        "audio/3gpp",
        "audio/amr-wb",
        "audio/mp4a",
        "audio/mpeg"
    )

    fun sanitizeRecordingFileName(
        channelName: String,
        programTitle: String,
        timestampStr: String,
        extension: String = "ts"
    ): String {
        val cleanChannel = channelName
            .replace(ILLEGAL_FILE_CHARS, "_")
            .replace("..", "_")
            .trim(' ', '.', '_')
            .take(36)
            .ifBlank { "Live" }
        val cleanProg = programTitle
            .replace(ILLEGAL_FILE_CHARS, "_")
            .replace("..", "_")
            .trim(' ', '.', '_')
            .take(32)
        val cleanTs = timestampStr.replace(ILLEGAL_FILE_CHARS, "").take(20).ifBlank { "rec" }
        val cleanExt = extension.trim().trimStart('.').lowercase(Locale.US)
            .takeIf { it in setOf("ts", "mp4", "flv", "mkv") } ?: "ts"
        return if (cleanProg.isNotEmpty()) {
            "${cleanChannel}_${cleanProg}_${cleanTs}.$cleanExt"
        } else {
            "${cleanChannel}_${cleanTs}.$cleanExt"
        }
    }

    fun formatExportFileName(
        channelName: String,
        programTitle: String,
        startedAtMs: Long,
        extension: String = "mp4"
    ): String {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(
            Date(if (startedAtMs > 0L) startedAtMs else System.currentTimeMillis())
        )
        return sanitizeRecordingFileName(channelName, programTitle, ts, extension)
    }

    fun replaceExtension(fileNameOrPath: String, newExtension: String): String {
        val cleanExt = newExtension.trim().trimStart('.').lowercase(Locale.US).ifBlank { "mp4" }
        val lastSlash = fileNameOrPath.lastIndexOf('/')
        val lastDot = fileNameOrPath.lastIndexOf('.')
        return if (lastDot > lastSlash) {
            "${fileNameOrPath.substring(0, lastDot)}.$cleanExt"
        } else {
            "$fileNameOrPath.$cleanExt"
        }
    }

    fun resolveRecordingExtension(sourceUrl: String, format: DvrRecordFormat): String = when (format) {
        DvrRecordFormat.TS, DvrRecordFormat.MP4_AUTO -> "ts"
        DvrRecordFormat.ORIGINAL -> guessContainerExtension(sourceUrl)
    }

    fun isMuxerSupportedVideoMime(mime: String): Boolean =
        mime.trim().lowercase(Locale.US) in SUPPORTED_MP4_VIDEO_MIMES

    fun isMuxerSupportedAudioMime(mime: String): Boolean =
        mime.trim().lowercase(Locale.US) in SUPPORTED_MP4_AUDIO_MIMES

    /**
     * True for audio MIME types that Android's MP4 MediaMuxer rejects directly
     * (e.g., AC3, E-AC3, MP2, DTS, FLAC, Opus, Vorbis, ALAC) and therefore benefit
     * from audio-only transcoding to AAC-LC while keeping video losslessly copied.
     */
    fun isAudioTranscodeCandidateMime(mime: String): Boolean {
        val clean = mime.trim().lowercase(Locale.US)
        return clean.startsWith("audio/") && clean !in SUPPORTED_MP4_AUDIO_MIMES
    }

    /**
     * Ensures presentation timestamps remain strictly non-decreasing across multi-part
     * segment boundaries when losslessly remuxing multiple clips into a single MP4.
     */
    fun computeMonotonicSamplePtsUs(
        rawPtsUs: Long,
        segmentBasePtsUs: Long,
        lastTrackPtsUs: Long,
        minStepUs: Long = 1_000L
    ): Long {
        val shifted = segmentBasePtsUs + rawPtsUs.coerceAtLeast(0L)
        return if (lastTrackPtsUs >= 0L && shifted <= lastTrackPtsUs) {
            lastTrackPtsUs + minStepUs.coerceAtLeast(1L)
        } else {
            shifted
        }
    }

    fun isHlsMasterPlaylist(text: String): Boolean =
        text.contains("#EXT-X-STREAM-INF", ignoreCase = true)

    fun isHlsPlaylistText(text: String): Boolean =
        text.trimStart().startsWith("#EXTM3U", ignoreCase = true)

    fun resolveRelativeUrl(baseUrl: String, ref: String): String {
        val trimmedRef = ref.trim()
        if (trimmedRef.startsWith("http://", true) || trimmedRef.startsWith("https://", true)) {
            return trimmedRef
        }
        return runCatching {
            URI(baseUrl.trim()).resolve(trimmedRef).toString()
        }.getOrDefault(trimmedRef)
    }

    fun parseHlsMasterBestVariant(playlistText: String, baseUrl: String): String? =
        parseHlsMasterVariantForPolicy(playlistText, baseUrl, DvrQualityPolicy.BEST)

    fun parseHlsMasterVariantForPolicy(
        playlistText: String,
        baseUrl: String,
        policy: DvrQualityPolicy
    ): String? {
        val lines = playlistText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val variants = mutableListOf<Pair<Long, String>>()
        var pendingBandwidth = -1L
        for (line in lines) {
            if (line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                pendingBandwidth = BANDWIDTH_REGEX.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            } else if (!line.startsWith("#") && pendingBandwidth >= 0L) {
                variants.add(pendingBandwidth to resolveRelativeUrl(baseUrl, line))
                pendingBandwidth = -1L
            }
        }
        if (variants.isEmpty()) return null
        return when (policy) {
            DvrQualityPolicy.BEST -> variants.maxByOrNull { it.first }?.second
            DvrQualityPolicy.BALANCED -> {
                val underCap = variants.filter { it.first <= BALANCED_MAX_BANDWIDTH_BPS }
                (underCap.maxByOrNull { it.first } ?: variants.minByOrNull { it.first })?.second
            }
        }
    }

    fun parseHlsMediaPlaylist(playlistText: String, baseUrl: String): HlsMediaPlaylist {
        val lines = playlistText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        var mediaSequence = 0L
        var targetDuration = 4.0
        var keyMethod = ""
        var keyUri = ""
        var keyIvHex = ""
        var isEndList = false
        val segments = mutableListOf<HlsSegment>()

        var nextDuration = 0.0
        var nextDiscontinuity = false
        var localIdx = 0L

        for (line in lines) {
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE", ignoreCase = true) -> {
                    mediaSequence = MEDIA_SEQ_REGEX.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                }
                line.startsWith("#EXT-X-TARGETDURATION", ignoreCase = true) -> {
                    targetDuration = TARGET_DUR_REGEX.find(line)?.groupValues?.get(1)?.toDoubleOrNull() ?: 4.0
                }
                line.startsWith("#EXT-X-KEY", ignoreCase = true) -> {
                    keyMethod = KEY_METHOD_REGEX.find(line)?.groupValues?.get(1).orEmpty().uppercase(Locale.US)
                    keyUri = KEY_URI_REGEX.find(line)?.groupValues?.get(1)?.let { resolveRelativeUrl(baseUrl, it) }.orEmpty()
                    keyIvHex = KEY_IV_REGEX.find(line)?.groupValues?.get(1).orEmpty()
                }
                line.startsWith("#EXT-X-DISCONTINUITY", ignoreCase = true) -> {
                    nextDiscontinuity = true
                }
                line.startsWith("#EXT-X-ENDLIST", ignoreCase = true) -> {
                    isEndList = true
                }
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    nextDuration = EXTINF_REGEX.find(line)?.groupValues?.get(1)?.toDoubleOrNull() ?: 2.0
                }
                !line.startsWith("#") -> {
                    val segUrl = resolveRelativeUrl(baseUrl, line)
                    segments.add(
                        HlsSegment(
                            url = segUrl,
                            sequence = mediaSequence + localIdx,
                            durationSec = if (nextDuration > 0.0) nextDuration else targetDuration,
                            isDiscontinuity = nextDiscontinuity
                        )
                    )
                    localIdx += 1L
                    nextDuration = 0.0
                    nextDiscontinuity = false
                }
            }
        }

        return HlsMediaPlaylist(
            mediaSequence = mediaSequence,
            targetDurationSec = targetDuration.coerceIn(1.0, 20.0),
            segments = segments,
            keyMethod = keyMethod,
            keyUri = keyUri,
            keyIvHex = keyIvHex,
            isEndList = isEndList
        )
    }

    /**
     * Finds the first MPEG-TS packet sync offset (0x47 repeated at 188-byte intervals)
     * so reconnected streams stitch cleanly on a valid packet boundary without visual corruption.
     */
    fun findTsSyncOffset(buffer: ByteArray, length: Int): Int {
        if (length <= 0) return -1
        val limit = length.coerceAtMost(buffer.size)
        for (i in 0 until limit) {
            if (buffer[i] != TS_SYNC_BYTE) continue
            val hasSecond = i + TS_PACKET_SIZE >= limit || buffer[i + TS_PACKET_SIZE] == TS_SYNC_BYTE
            val hasThird = i + TS_PACKET_SIZE * 2 >= limit || buffer[i + TS_PACKET_SIZE * 2] == TS_SYNC_BYTE
            if (hasSecond && hasThird && i + TS_PACKET_SIZE < limit) {
                return i
            }
        }
        // Fallback: if buffer is smaller than 2 packets, match single leading 0x47
        for (i in 0 until limit) {
            if (buffer[i] == TS_SYNC_BYTE) return i
        }
        return -1
    }

    fun computeReconnectBackoffMs(attempt: Int): Long = when {
        attempt <= 1 -> 1_000L
        attempt == 2 -> 2_000L
        attempt == 3 -> 4_000L
        attempt == 4 -> 6_000L
        else -> 8_000L
    }

    fun guessContainerExtension(url: String, contentType: String = ""): String {
        val lowerUrl = url.lowercase(Locale.US).substringBefore('?').substringBefore('#')
        val lowerCt = contentType.lowercase(Locale.US)
        return when {
            lowerUrl.endsWith(".m3u8") || lowerCt.contains("mpegurl") || lowerUrl.endsWith(".ts") || lowerCt.contains("mp2t") -> "ts"
            lowerUrl.endsWith(".mp4") || lowerCt.contains("video/mp4") -> "mp4"
            lowerUrl.endsWith(".flv") || lowerCt.contains("x-flv") -> "flv"
            lowerUrl.endsWith(".mkv") || lowerCt.contains("matroska") -> "mkv"
            else -> "ts"
        }
    }

    fun mimeTypeForExtension(ext: String): String = when (ext.trimStart('.').lowercase(Locale.US)) {
        "mp4" -> "video/mp4"
        "flv" -> "video/x-flv"
        "mkv" -> "video/x-matroska"
        else -> "video/mp2t"
    }

    fun formatDuration(totalSeconds: Long): String {
        val safe = totalSeconds.coerceAtLeast(0L)
        val hours = safe / 3600L
        val mins = (safe % 3600L) / 60L
        val secs = safe % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }

    fun formatBytes(bytes: Long): String {
        val safe = abs(bytes)
        return when {
            safe >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f GB", safe / (1024.0 * 1024.0 * 1024.0))
            safe >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
            safe >= 1024L -> String.format(Locale.US, "%.0f KB", safe / 1024.0)
            else -> "${safe} B"
        }
    }

    fun hexToBytes16(hex: String, fallbackSequence: Long): ByteArray {
        val clean = hex.trim().removePrefix("0x").removePrefix("0X")
        if (clean.length in 1..32 && clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            val padded = clean.padStart(32, '0')
            return ByteArray(16) { idx ->
                padded.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
            }
        }
        val iv = ByteArray(16)
        var seq = fallbackSequence
        for (i in 15 downTo 8) {
            iv[i] = (seq and 0xFFL).toByte()
            seq = seq ushr 8
        }
        return iv
    }
}
