package com.example.dvr

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Audio-only transcoder used by [LosslessMp4Remuxer] when a recording has an
 * MP4-incompatible audio track (e.g. AC3, E-AC3, MP2, DTS, FLAC, Opus, Vorbis).
 * Video stays 100% losslessly stream-copied while audio is decoded to PCM-16
 * and re-encoded to universal AAC-LC (audio/mp4a-latm).
 */
internal class AudioToAacTranscoder private constructor(
    val sourceMime: String,
    val outputFormat: MediaFormat,
    private val decoder: MediaCodec,
    private val encoder: MediaCodec,
    private var decoderChannels: Int,
    private val encoderChannels: Int
) : Closeable {

    private val decInfo = MediaCodec.BufferInfo()
    private val encInfo = MediaCodec.BufferInfo()
    private var lastEncodedPtsUs = -1L
    private var lastQueuedPtsUs = -1L
    private var pcmScratch = ByteArray(0)
    private var stereoScratch = ByteArray(0)
    private var pendingMuxerTrackIndex = -1
    private var pendingMuxer: MediaMuxer? = null

    fun attachMuxer(muxer: MediaMuxer, audioTrackIndex: Int) {
        pendingMuxer = muxer
        pendingMuxerTrackIndex = audioTrackIndex
    }

    /**
     * Feeds one compressed audio sample into the decoder and drains any ready
     * PCM / AAC frames into the attached [MediaMuxer].
     */
    fun processSample(data: ByteBuffer, size: Int, ptsUs: Long, flags: Int) {
        if (size <= 0) return
        val inIndex = decoder.dequeueInputBuffer(TIMEOUT_US)
        if (inIndex >= 0) {
            val inBuf = decoder.getInputBuffer(inIndex)
            if (inBuf != null) {
                inBuf.clear()
                val copyLen = size.coerceAtMost(inBuf.capacity())
                val dup = data.duplicate()
                dup.position(0)
                dup.limit(copyLen)
                inBuf.put(dup)
                decoder.queueInputBuffer(inIndex, 0, copyLen, ptsUs.coerceAtLeast(0L), flags)
            }
        }
        drainDecoder(endOfStream = false)
        drainEncoder(endOfStream = false)
    }

    /**
     * Signals end-of-stream through both decoder and encoder and flushes remaining AAC frames.
     */
    fun finish() {
        runCatching {
            val inIndex = decoder.dequeueInputBuffer(END_TIMEOUT_US)
            if (inIndex >= 0) {
                decoder.queueInputBuffer(
                    inIndex,
                    0,
                    0,
                    (lastEncodedPtsUs + 1_000L).coerceAtLeast(0L),
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
            }
        }
        drainDecoder(endOfStream = true)
        runCatching {
            val encIn = encoder.dequeueInputBuffer(END_TIMEOUT_US)
            if (encIn >= 0) {
                encoder.queueInputBuffer(
                    encIn,
                    0,
                    0,
                    (lastEncodedPtsUs + 1_000L).coerceAtLeast(0L),
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
            }
        }
        drainEncoder(endOfStream = true)
    }

    private fun drainDecoder(endOfStream: Boolean) {
        var guard = 0
        var emptyPolls = 0
        val maxLoops = if (endOfStream) 256 else 16
        while (guard++ < maxLoops) {
            val outIndex = decoder.dequeueOutputBuffer(decInfo, if (endOfStream) END_TIMEOUT_US else 0L)
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return
                    emptyPolls += 1
                    if (emptyPolls > MAX_EOS_EMPTY_POLLS) return
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    emptyPolls = 0
                    val fmt = decoder.outputFormat
                    if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        decoderChannels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                    }
                }
                outIndex >= 0 -> {
                    emptyPolls = 0
                    val outBuf = decoder.getOutputBuffer(outIndex)
                    val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    if (outBuf != null && decInfo.size > 0) {
                        queuePcmToEncoder(outBuf, decInfo.offset, decInfo.size, decInfo.presentationTimeUs)
                    }
                    decoder.releaseOutputBuffer(outIndex, false)
                    drainEncoder(endOfStream = false)
                    if (isEos) return
                }
                else -> return
            }
        }
    }

    private fun queuePcmToEncoder(src: ByteBuffer, offset: Int, size: Int, ptsUs: Long) {
        val dup = src.duplicate()
        dup.position(offset)
        dup.limit(offset + size)
        if (pcmScratch.size < size) {
            pcmScratch = ByteArray(size)
        }
        dup.get(pcmScratch, 0, size)

        val bytesToFeed: ByteArray
        val lengthToFeed: Int
        if (decoderChannels > encoderChannels && encoderChannels == 2 && decoderChannels >= 3) {
            // Downmix multi-channel PCM-16LE (e.g. 5.1 AC3/E-AC3) to stereo cleanly
            val sampleCount = size / (2 * decoderChannels)
            val needed = sampleCount * 4
            if (stereoScratch.size < needed) {
                stereoScratch = ByteArray(needed)
            }
            val inShorts = ByteBuffer.wrap(pcmScratch, 0, size).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val outShorts = ByteBuffer.wrap(stereoScratch, 0, needed).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            for (i in 0 until sampleCount) {
                val base = i * decoderChannels
                val left = inShorts.get(base).toInt()
                val right = inShorts.get(base + 1).toInt()
                val center = if (decoderChannels >= 3) inShorts.get(base + 2).toInt() else 0
                val mixL = (left + (center * 707) / 1000).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                val mixR = (right + (center * 707) / 1000).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                outShorts.put(mixL.toShort())
                outShorts.put(mixR.toShort())
            }
            bytesToFeed = stereoScratch
            lengthToFeed = needed
        } else {
            bytesToFeed = pcmScratch
            lengthToFeed = size
        }

        var cursor = 0
        var inputRetries = 0
        while (cursor < lengthToFeed) {
            val encInIndex = encoder.dequeueInputBuffer(TIMEOUT_US)
            if (encInIndex < 0) {
                drainEncoder(endOfStream = false)
                inputRetries += 1
                if (inputRetries >= MAX_INPUT_DEQUEUE_RETRIES) {
                    break
                }
                continue
            }
            inputRetries = 0
            val encBuf = encoder.getInputBuffer(encInIndex) ?: break
            encBuf.clear()
            val chunk = (lengthToFeed - cursor).coerceAtMost(encBuf.capacity())
            encBuf.put(bytesToFeed, cursor, chunk)
            val safePts = StreamRecorderMath.computeMonotonicSamplePtsUs(
                rawPtsUs = ptsUs.coerceAtLeast(0L),
                segmentBasePtsUs = 0L,
                lastTrackPtsUs = maxOf(lastEncodedPtsUs, lastQueuedPtsUs),
                minStepUs = 1_000L
            )
            lastQueuedPtsUs = safePts
            encoder.queueInputBuffer(encInIndex, 0, chunk, safePts, 0)
            cursor += chunk
            drainEncoder(endOfStream = false)
        }
    }

    private fun drainEncoder(endOfStream: Boolean) {
        val muxer = pendingMuxer ?: return
        if (pendingMuxerTrackIndex < 0) return

        var guard = 0
        var emptyPolls = 0
        val maxLoops = if (endOfStream) 256 else 16
        while (guard++ < maxLoops) {
            val outIndex = encoder.dequeueOutputBuffer(encInfo, if (endOfStream) END_TIMEOUT_US else 0L)
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return
                    emptyPolls += 1
                    if (emptyPolls > MAX_EOS_EMPTY_POLLS) return
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    emptyPolls = 0
                    // Format already registered with valid AAC-LC csd-0 before muxer.start()
                }
                outIndex >= 0 -> {
                    emptyPolls = 0
                    val outBuf = encoder.getOutputBuffer(outIndex)
                    val isConfig = (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    val isEos = (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    if (outBuf != null && encInfo.size > 0 && !isConfig) {
                        val adjustedPts = StreamRecorderMath.computeMonotonicSamplePtsUs(
                            rawPtsUs = encInfo.presentationTimeUs,
                            segmentBasePtsUs = 0L,
                            lastTrackPtsUs = lastEncodedPtsUs,
                            minStepUs = 1_000L
                        )
                        lastEncodedPtsUs = adjustedPts
                        encInfo.presentationTimeUs = adjustedPts
                        outBuf.position(encInfo.offset)
                        outBuf.limit(encInfo.offset + encInfo.size)
                        muxer.writeSampleData(pendingMuxerTrackIndex, outBuf, encInfo)
                    }
                    encoder.releaseOutputBuffer(outIndex, false)
                    if (isEos) return
                }
                else -> return
            }
        }
    }

    override fun close() {
        runCatching { decoder.stop() }
        runCatching { decoder.release() }
        runCatching { encoder.stop() }
        runCatching { encoder.release() }
    }

    companion object {
        private const val AAC_MIME = MediaFormat.MIMETYPE_AUDIO_AAC
        private const val DEFAULT_AAC_BITRATE = 128_000
        private const val TIMEOUT_US = 10_000L
        private const val END_TIMEOUT_US = 15_000L
        private const val MAX_EOS_EMPTY_POLLS = 12
        private const val MAX_INPUT_DEQUEUE_RETRIES = 24
        private val AAC_SAMPLE_RATES = intArrayOf(
            96000, 88200, 64000, 48000, 44100, 32000,
            24000, 22050, 16000, 12000, 11025, 8000, 7350
        )

        fun tryCreate(sourceFormat: MediaFormat, sourceMime: String): AudioToAacTranscoder? {
            var decoder: MediaCodec? = null
            var encoder: MediaCodec? = null
            return try {
                val sampleRate = if (sourceFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    sourceFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8000, 96000)
                } else {
                    48000
                }
                val rawChannels = if (sourceFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                    sourceFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                } else {
                    2
                }
                val outChannels = rawChannels.coerceAtMost(2)
                val outSampleRate = nearestAacSampleRate(sampleRate)

                decoder = MediaCodec.createDecoderByType(sourceMime).apply {
                    configure(sourceFormat, null, null, 0)
                    start()
                }

                val encFormat = MediaFormat.createAudioFormat(AAC_MIME, outSampleRate, outChannels).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, if (outChannels == 1) 96_000 else DEFAULT_AAC_BITRATE)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
                    setByteBuffer("csd-0", buildAacLcCsd0(outSampleRate, outChannels))
                }
                encoder = MediaCodec.createEncoderByType(AAC_MIME).apply {
                    configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }

                AudioToAacTranscoder(
                    sourceMime = sourceMime,
                    outputFormat = encFormat,
                    decoder = decoder,
                    encoder = encoder,
                    decoderChannels = rawChannels,
                    encoderChannels = outChannels
                )
            } catch (_: Throwable) {
                runCatching { decoder?.release() }
                runCatching { encoder?.release() }
                null
            }
        }

        private fun nearestAacSampleRate(sampleRate: Int): Int {
            return AAC_SAMPLE_RATES.minByOrNull { kotlin.math.abs(it - sampleRate) } ?: 48000
        }

        /**
         * Builds the 2-byte ISO 14496-3 AudioSpecificConfig (csd-0) for AAC-LC so MediaMuxer
         * can start immediately without waiting for the first encoded frame.
         */
        private fun buildAacLcCsd0(sampleRate: Int, channelCount: Int): ByteBuffer {
            val srIndex = AAC_SAMPLE_RATES.indexOf(sampleRate).takeIf { it >= 0 } ?: 3 // 48kHz
            val audioObjectType = 2 // AAC-LC
            val b0 = ((audioObjectType shl 3) or (srIndex ushr 1)) and 0xFF
            val b1 = (((srIndex and 0x01) shl 7) or ((channelCount and 0x0F) shl 3)) and 0xFF
            return ByteBuffer.wrap(byteArrayOf(b0.toByte(), b1.toByte()))
        }
    }
}
