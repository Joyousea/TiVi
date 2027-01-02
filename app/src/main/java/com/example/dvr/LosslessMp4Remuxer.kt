package com.example.dvr

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.io.File
import java.io.FileDescriptor
import java.nio.ByteBuffer

/**
 * Zero-dependency lossless MP4 remuxer using Android MediaExtractor + MediaMuxer.
 * Copies compressed video/audio samples directly without re-encoding ("秒转 .mp4"),
 * supporting single or multi-part recordings, local File paths, and SAF content:// URIs.
 */
object LosslessMp4Remuxer {

    private const val INITIAL_SAMPLE_BUFFER_BYTES = 2 * 1024 * 1024 // 2 MB
    private const val MAX_SAMPLE_BUFFER_BYTES = 16 * 1024 * 1024 // 16 MB safety cap
    private const val SEGMENT_GAP_US = 33_000L

    fun remuxToFile(
        context: Context,
        inputPathsOrUris: List<String>,
        outputFile: File,
        onProgress: (Int) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): Mp4RemuxResult {
        outputFile.parentFile?.mkdirs()
        if (outputFile.exists()) runCatching { outputFile.delete() }
        val result = remuxInternal(
            context = context,
            inputPathsOrUris = inputPathsOrUris,
            createMuxer = { MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4) },
            onProgress = onProgress,
            isCancelled = isCancelled
        )
        return if (result.ok && outputFile.exists() && outputFile.length() > 0L) {
            result.copy(
                outputPathOrUri = outputFile.absolutePath,
                outputDisplayName = outputFile.name,
                bytesWritten = outputFile.length()
            )
        } else {
            runCatching { outputFile.delete() }
            if (!result.ok) result else Mp4RemuxResult(ok = false, errorMessage = "导出的 MP4 文件为空")
        }
    }

    fun remuxToFd(
        context: Context,
        inputPathsOrUris: List<String>,
        outputFd: FileDescriptor,
        outputUriStr: String,
        displayName: String,
        onProgress: (Int) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): Mp4RemuxResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return Mp4RemuxResult(ok = false, errorMessage = "当前系统不支持直接写入该文件描述符")
        }
        val result = remuxInternal(
            context = context,
            inputPathsOrUris = inputPathsOrUris,
            createMuxer = { MediaMuxer(outputFd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4) },
            onProgress = onProgress,
            isCancelled = isCancelled
        )
        return if (result.ok) {
            result.copy(outputPathOrUri = outputUriStr, outputDisplayName = displayName)
        } else {
            result
        }
    }

    private fun remuxInternal(
        context: Context,
        inputPathsOrUris: List<String>,
        createMuxer: () -> MediaMuxer,
        onProgress: (Int) -> Unit,
        isCancelled: () -> Boolean
    ): Mp4RemuxResult {
        val startElapsed = SystemClock.elapsedRealtime()
        val validInputs = inputPathsOrUris.filter { it.isNotBlank() }
        if (validInputs.isEmpty()) {
            return Mp4RemuxResult(ok = false, errorMessage = "找不到可转换的录像源文件")
        }

        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var videoTrackIncluded = false
        var audioTrackIncluded = false
        var skippedAudioCodec = ""
        var transcodedAudioCodec = ""
        var audioTranscoder: AudioToAacTranscoder? = null
        var muxerVideoTrack = -1
        var muxerAudioTrack = -1
        var targetVideoMime = ""
        var targetAudioMime = ""
        var lastVideoPtsUs = -1L
        var lastAudioPtsUs = -1L
        var segmentBasePtsUs = 0L
        var totalSamplesWritten = 0L
        var sampleBuffer = ByteBuffer.allocateDirect(INITIAL_SAMPLE_BUFFER_BYTES)
        val bufferInfo = MediaCodec.BufferInfo()

        // Estimate total duration across inputs for smooth progress feedback
        val estimatedTotalDurationUs = estimateTotalDurationUs(context, validInputs)
        var lastReportedPct = -1
        fun emitProgress(pct: Int) {
            val safe = pct.coerceIn(0, 100)
            if (safe != lastReportedPct) {
                lastReportedPct = safe
                onProgress(safe)
            }
        }

        emitProgress(2)
        try {
            muxer = createMuxer()

            for ((partIndex, rawInput) in validInputs.withIndex()) {
                if (isCancelled()) {
                    return Mp4RemuxResult(ok = false, errorMessage = "已取消导出")
                }

                val extractor = MediaExtractor()
                var pfd: ParcelFileDescriptor? = null
                try {
                    pfd = attachDataSource(context, extractor, rawInput)
                    val trackCount = extractor.trackCount
                    var srcVideoTrack = -1
                    var srcAudioTrack = -1
                    var srcVideoFormat: MediaFormat? = null
                    var srcAudioFormat: MediaFormat? = null
                    var firstVideoMime = ""
                    var firstAudioMime = ""

                    var incompatibleAudioTrack = -1
                    var incompatibleAudioFormat: MediaFormat? = null
                    var incompatibleAudioMime = ""

                    for (i in 0 until trackCount) {
                        val fmt = extractor.getTrackFormat(i)
                        val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty().lowercase()
                        when {
                            mime.startsWith("video/") && srcVideoTrack == -1 -> {
                                if (StreamRecorderMath.isMuxerSupportedVideoMime(mime)) {
                                    srcVideoTrack = i
                                    srcVideoFormat = fmt
                                    firstVideoMime = mime
                                }
                            }
                            mime.startsWith("audio/") && srcAudioTrack == -1 -> {
                                if (StreamRecorderMath.isMuxerSupportedAudioMime(mime)) {
                                    srcAudioTrack = i
                                    srcAudioFormat = fmt
                                    firstAudioMime = mime
                                } else if (incompatibleAudioTrack == -1 && StreamRecorderMath.isAudioTranscodeCandidateMime(mime)) {
                                    incompatibleAudioTrack = i
                                    incompatibleAudioFormat = fmt
                                    incompatibleAudioMime = mime
                                }
                            }
                        }
                    }

                    if (!muxerStarted) {
                        if (srcVideoTrack >= 0 && srcVideoFormat != null) {
                            muxerVideoTrack = muxer.addTrack(srcVideoFormat)
                            videoTrackIncluded = true
                            targetVideoMime = firstVideoMime
                            extractor.selectTrack(srcVideoTrack)
                        }
                        if (srcAudioTrack >= 0 && srcAudioFormat != null) {
                            muxerAudioTrack = muxer.addTrack(srcAudioFormat)
                            audioTrackIncluded = true
                            targetAudioMime = firstAudioMime
                            extractor.selectTrack(srcAudioTrack)
                        } else if (incompatibleAudioTrack >= 0 && incompatibleAudioFormat != null) {
                            val transcoder = AudioToAacTranscoder.tryCreate(
                                sourceFormat = incompatibleAudioFormat,
                                sourceMime = incompatibleAudioMime
                            )
                            if (transcoder != null) {
                                audioTranscoder = transcoder
                                muxerAudioTrack = muxer.addTrack(transcoder.outputFormat)
                                transcoder.attachMuxer(muxer, muxerAudioTrack)
                                audioTrackIncluded = true
                                targetAudioMime = incompatibleAudioMime
                                transcodedAudioCodec = incompatibleAudioMime.substringAfter('/').uppercase()
                                srcAudioTrack = incompatibleAudioTrack
                                firstAudioMime = incompatibleAudioMime
                                extractor.selectTrack(srcAudioTrack)
                            } else if (skippedAudioCodec.isBlank()) {
                                skippedAudioCodec = incompatibleAudioMime.substringAfter('/').uppercase()
                            }
                        }
                        if (!videoTrackIncluded && !audioTrackIncluded) {
                            return Mp4RemuxResult(
                                ok = false,
                                errorMessage = "未检测到 MP4 兼容的视频或音频轨"
                            )
                        }
                        muxer.start()
                        muxerStarted = true
                    } else {
                        // Subsequent segments: only include tracks matching the started muxer MIME types
                        if (videoTrackIncluded && srcVideoTrack >= 0 && firstVideoMime == targetVideoMime) {
                            extractor.selectTrack(srcVideoTrack)
                        } else {
                            srcVideoTrack = -1
                        }
                        val activeTranscoder = audioTranscoder
                        if (activeTranscoder != null) {
                            if (incompatibleAudioTrack >= 0 && incompatibleAudioMime == activeTranscoder.sourceMime) {
                                srcAudioTrack = incompatibleAudioTrack
                                firstAudioMime = incompatibleAudioMime
                                extractor.selectTrack(srcAudioTrack)
                            } else {
                                srcAudioTrack = -1
                            }
                        } else if (audioTrackIncluded && srcAudioTrack >= 0 && firstAudioMime == targetAudioMime) {
                            extractor.selectTrack(srcAudioTrack)
                        } else {
                            srcAudioTrack = -1
                        }
                    }

                    var segMaxPtsUs = 0L
                    while (true) {
                        if (isCancelled()) {
                            return Mp4RemuxResult(ok = false, errorMessage = "已取消导出")
                        }
                        val srcTrack = extractor.sampleTrackIndex
                        if (srcTrack < 0) break

                        val dstTrack = when (srcTrack) {
                            srcVideoTrack -> muxerVideoTrack
                            srcAudioTrack -> muxerAudioTrack
                            else -> {
                                extractor.advance()
                                continue
                            }
                        }

                        // Ensure sample buffer fits large 4K/IDR frames without throwing BufferOverflowException
                        val sampleSizeGuess = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            extractor.sampleSize.coerceAtLeast(0L)
                        } else {
                            0L
                        }
                        if (sampleSizeGuess > sampleBuffer.capacity() && sampleSizeGuess <= MAX_SAMPLE_BUFFER_BYTES) {
                            sampleBuffer = ByteBuffer.allocateDirect((sampleSizeGuess * 1.25).toInt())
                        }

                        sampleBuffer.clear()
                        val readSize = extractor.readSampleData(sampleBuffer, 0)
                        if (readSize < 0) break

                        val flags = extractor.sampleFlags
                        val isCodecConfig = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                            (flags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0 &&
                            readSize == 0
                        if (readSize > 0 && !isCodecConfig) {
                            val rawPts = extractor.sampleTime
                            val adjustedPts = if (dstTrack == muxerVideoTrack) {
                                StreamRecorderMath.computeMonotonicSamplePtsUs(
                                    rawPtsUs = rawPts,
                                    segmentBasePtsUs = segmentBasePtsUs,
                                    lastTrackPtsUs = lastVideoPtsUs
                                ).also { lastVideoPtsUs = it }
                            } else {
                                StreamRecorderMath.computeMonotonicSamplePtsUs(
                                    rawPtsUs = rawPts,
                                    segmentBasePtsUs = segmentBasePtsUs,
                                    lastTrackPtsUs = lastAudioPtsUs
                                ).also { lastAudioPtsUs = it }
                            }
                            if (adjustedPts > segMaxPtsUs) segMaxPtsUs = adjustedPts

                            var muxFlags = 0
                            if ((flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                                muxFlags = muxFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                            }
                            sampleBuffer.position(0)
                            sampleBuffer.limit(readSize)
                            val activeTranscoder = audioTranscoder
                            if (dstTrack == muxerAudioTrack && activeTranscoder != null) {
                                activeTranscoder.processSample(sampleBuffer, readSize, adjustedPts, muxFlags)
                            } else {
                                bufferInfo.set(0, readSize, adjustedPts, muxFlags)
                                muxer.writeSampleData(dstTrack, sampleBuffer, bufferInfo)
                            }
                            totalSamplesWritten += 1L

                            if (totalSamplesWritten % 120L == 0L) {
                                val pct = if (estimatedTotalDurationUs > 0L) {
                                    ((adjustedPts * 96L) / estimatedTotalDurationUs).toInt().coerceIn(5, 96)
                                } else {
                                    (((partIndex + 1).toFloat() / validInputs.size) * 85f).toInt()
                                }
                                emitProgress(pct)
                            }
                        }

                        if (!extractor.advance()) break
                    }

                    segmentBasePtsUs = maxOf(lastVideoPtsUs, lastAudioPtsUs, segMaxPtsUs) + SEGMENT_GAP_US
                } finally {
                    runCatching { extractor.release() }
                    runCatching { pfd?.close() }
                }
            }

            if (!muxerStarted || totalSamplesWritten <= 0L) {
                return Mp4RemuxResult(ok = false, errorMessage = "源文件无有效音视频帧")
            }

            audioTranscoder?.finish()
            muxer.stop()
            muxerStarted = false
            emitProgress(100)
            val elapsedMs = (SystemClock.elapsedRealtime() - startElapsed).coerceAtLeast(1L)
            return Mp4RemuxResult(
                ok = true,
                elapsedMs = elapsedMs,
                videoTrackIncluded = videoTrackIncluded,
                audioTrackIncluded = audioTrackIncluded,
                skippedAudioCodec = if (audioTrackIncluded) "" else skippedAudioCodec,
                transcodedAudioCodec = transcodedAudioCodec
            )
        } catch (e: Exception) {
            val friendly = when {
                e.message?.contains("codec", true) == true -> "源编码格式与 MP4 容器不兼容"
                e.message?.contains("space", true) == true -> "存储空间不足，无法导出 MP4"
                else -> "无损封装失败：${e.message?.take(60) ?: "源文件已损坏"}"
            }
            return Mp4RemuxResult(ok = false, errorMessage = friendly)
        } finally {
            runCatching { audioTranscoder?.close() }
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
        }
    }

    private fun attachDataSource(
        context: Context,
        extractor: MediaExtractor,
        pathOrUri: String
    ): ParcelFileDescriptor? {
        return if (pathOrUri.startsWith("content://")) {
            val pfd = context.contentResolver.openFileDescriptor(Uri.parse(pathOrUri), "r")
                ?: throw IllegalStateException("无法打开外接存储录像文件")
            extractor.setDataSource(pfd.fileDescriptor)
            pfd
        } else {
            val f = File(pathOrUri)
            if (!f.exists() || f.length() <= 0L) {
                throw IllegalStateException("录像文件不存在或已清空")
            }
            extractor.setDataSource(f.absolutePath)
            null
        }
    }

    private fun estimateTotalDurationUs(context: Context, inputs: List<String>): Long {
        var total = 0L
        for (raw in inputs) {
            val extractor = MediaExtractor()
            var pfd: ParcelFileDescriptor? = null
            try {
                pfd = attachDataSource(context, extractor, raw)
                var maxTrackDur = 0L
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                        val d = fmt.getLong(MediaFormat.KEY_DURATION)
                        if (d > maxTrackDur) maxTrackDur = d
                    }
                }
                total += maxTrackDur
            } catch (_: Exception) {
                // Ignore duration probing failure
            } finally {
                runCatching { extractor.release() }
                runCatching { pfd?.close() }
            }
        }
        return total
    }
}
