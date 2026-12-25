package com.example

import com.example.dvr.DvrQualityPolicy
import com.example.dvr.DvrRecordFormat
import com.example.dvr.RecordingItem
import com.example.dvr.RecordingStatus
import com.example.dvr.StreamRecorderMath
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamRecorderMathTest {

    @Test
    fun sanitizeRecordingFileName_stripsIllegalCharsAndPathTraversal() {
        val result = StreamRecorderMath.sanitizeRecordingFileName(
            channelName = "CCTV-1 / 综合:高清",
            programTitle = "..新闻*联播?",
            timestampStr = "20261225_120000",
            extension = "TS"
        )
        assertFalse(result.contains('/'))
        assertFalse(result.contains(':'))
        assertFalse(result.contains('*'))
        assertFalse(result.contains('?'))
        assertFalse(result.contains(".."))
        assertTrue(result.endsWith(".ts"))
    }

    @Test
    fun parseHlsMasterBestVariant_selectsHighestBandwidthAndResolvesRelative() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
            low/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1920x1080
            high/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1800000,RESOLUTION=1280x720
            mid/index.m3u8
        """.trimIndent()
        assertTrue(StreamRecorderMath.isHlsMasterPlaylist(master))
        val best = StreamRecorderMath.parseHlsMasterBestVariant(
            master,
            "https://live.example.com/channels/master.m3u8"
        )
        assertEquals("https://live.example.com/channels/high/index.m3u8", best)

        val balanced = StreamRecorderMath.parseHlsMasterVariantForPolicy(
            master,
            "https://live.example.com/channels/master.m3u8",
            DvrQualityPolicy.BALANCED
        )
        assertEquals("https://live.example.com/channels/mid/index.m3u8", balanced)
    }

    @Test
    fun resolveRecordingExtension_respectsFormatModes() {
        assertEquals("ts", StreamRecorderMath.resolveRecordingExtension("https://a.com/live.mp4", DvrRecordFormat.TS))
        assertEquals("ts", StreamRecorderMath.resolveRecordingExtension("https://a.com/live.mp4", DvrRecordFormat.MP4_AUTO))
        assertEquals("mp4", StreamRecorderMath.resolveRecordingExtension("https://a.com/live.mp4", DvrRecordFormat.ORIGINAL))
        assertEquals("flv", StreamRecorderMath.resolveRecordingExtension("https://a.com/live.flv", DvrRecordFormat.ORIGINAL))
        assertEquals("ts", StreamRecorderMath.resolveRecordingExtension("https://a.com/live.m3u8", DvrRecordFormat.ORIGINAL))
    }

    @Test
    fun muxerCodecCompatibilityAndExtensionReplace_workCorrectly() {
        assertTrue(StreamRecorderMath.isMuxerSupportedVideoMime("video/avc"))
        assertTrue(StreamRecorderMath.isMuxerSupportedVideoMime("video/hevc"))
        assertFalse(StreamRecorderMath.isMuxerSupportedVideoMime("video/mpeg2"))

        assertTrue(StreamRecorderMath.isMuxerSupportedAudioMime("audio/mp4a-latm"))
        assertFalse(StreamRecorderMath.isMuxerSupportedAudioMime("audio/ac3"))
        assertFalse(StreamRecorderMath.isMuxerSupportedAudioMime("audio/mpeg-L2"))

        assertTrue(StreamRecorderMath.isAudioTranscodeCandidateMime("audio/ac3"))
        assertTrue(StreamRecorderMath.isAudioTranscodeCandidateMime("audio/eac3"))
        assertTrue(StreamRecorderMath.isAudioTranscodeCandidateMime("audio/mpeg-L2"))
        assertFalse(StreamRecorderMath.isAudioTranscodeCandidateMime("audio/mp4a-latm"))
        assertFalse(StreamRecorderMath.isAudioTranscodeCandidateMime("video/avc"))

        assertEquals("/sdcard/rec/test.mp4", StreamRecorderMath.replaceExtension("/sdcard/rec/test.ts", "mp4"))
        assertEquals("/sdcard/rec.v1/clip.mp4", StreamRecorderMath.replaceExtension("/sdcard/rec.v1/clip", "MP4"))
    }

    @Test
    fun computeMonotonicSamplePtsUs_guaranteesStrictlyIncreasingTimestamps() {
        assertEquals(0L, StreamRecorderMath.computeMonotonicSamplePtsUs(0L, 0L, -1L))
        assertEquals(40_000L, StreamRecorderMath.computeMonotonicSamplePtsUs(40_000L, 0L, 0L))
        // When a reconnected segment resets raw PTS back to 0, it shifts past lastTrackPtsUs
        val stitched = StreamRecorderMath.computeMonotonicSamplePtsUs(
            rawPtsUs = 0L,
            segmentBasePtsUs = 100_000L,
            lastTrackPtsUs = 90_000L
        )
        assertTrue(stitched > 90_000L)
        // Even if raw PTS + base somehow drops behind lastTrackPtsUs, monotonic guard bumps it
        val bumped = StreamRecorderMath.computeMonotonicSamplePtsUs(
            rawPtsUs = 0L,
            segmentBasePtsUs = 50_000L,
            lastTrackPtsUs = 90_000L
        )
        assertEquals(91_000L, bumped)
    }

    @Test
    fun recordingItem_formatAndExportHelpers_behaveCorrectly() {
        val tsItem = RecordingItem(
            id = "r1",
            channelId = "c1",
            channelName = "CCTV-1",
            mimeType = "video/mp2t",
            bytesWritten = 1024L,
            status = RecordingStatus.COMPLETED,
            recordedFormat = "ts"
        )
        assertFalse(tsItem.isMp4Container())
        assertTrue(tsItem.canExportToMp4())
        assertEquals("TS", tsItem.displayFormatTag())

        val dualItem = tsItem.copy(exportedMp4Uri = "/tmp/out.mp4")
        assertTrue(dualItem.hasExportedMp4())
        assertEquals("TS·MP4", dualItem.displayFormatTag())

        val mp4Item = tsItem.copy(mimeType = "video/mp4", recordedFormat = "mp4")
        assertTrue(mp4Item.isMp4Container())
        assertEquals("MP4", mp4Item.displayFormatTag())

        val activeItem = tsItem.copy(status = RecordingStatus.RECORDING)
        assertFalse(activeItem.canExportToMp4())
    }

    @Test
    fun parseHlsMediaPlaylist_parsesSequenceKeyDiscontinuityAndRelativeUrls() {
        val media = """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:120
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin",IV=0x00000000000000000000000000000078
            #EXTINF:5.5,
            seg_120.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:6.0,
            https://cdn2.example.com/seg_121.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val parsed = StreamRecorderMath.parseHlsMediaPlaylist(
            media,
            "https://cdn.example.com/stream/live.m3u8"
        )
        assertEquals(120L, parsed.mediaSequence)
        assertEquals("AES-128", parsed.keyMethod)
        assertEquals("https://cdn.example.com/stream/key.bin", parsed.keyUri)
        assertEquals("00000000000000000000000000000078", parsed.keyIvHex)
        assertTrue(parsed.isEndList)
        assertEquals(2, parsed.segments.size)
        assertEquals("https://cdn.example.com/stream/seg_120.ts", parsed.segments[0].url)
        assertEquals(120L, parsed.segments[0].sequence)
        assertFalse(parsed.segments[0].isDiscontinuity)
        assertEquals("https://cdn2.example.com/seg_121.ts", parsed.segments[1].url)
        assertEquals(121L, parsed.segments[1].sequence)
        assertTrue(parsed.segments[1].isDiscontinuity)
    }

    @Test
    fun findTsSyncOffset_realignsAfterCorruptPrefix() {
        val prefix = 37
        val buf = ByteArray(prefix + StreamRecorderMath.TS_PACKET_SIZE * 3) { 0x11 }
        buf[prefix] = StreamRecorderMath.TS_SYNC_BYTE
        buf[prefix + StreamRecorderMath.TS_PACKET_SIZE] = StreamRecorderMath.TS_SYNC_BYTE
        buf[prefix + StreamRecorderMath.TS_PACKET_SIZE * 2] = StreamRecorderMath.TS_SYNC_BYTE
        buf[5] = StreamRecorderMath.TS_SYNC_BYTE

        val offset = StreamRecorderMath.findTsSyncOffset(buf, buf.size)
        assertEquals(prefix, offset)
    }

    @Test
    fun reconnectBackoffAndFormatting_behaveAsExpected() {
        assertEquals(1_000L, StreamRecorderMath.computeReconnectBackoffMs(1))
        assertEquals(2_000L, StreamRecorderMath.computeReconnectBackoffMs(2))
        assertEquals(4_000L, StreamRecorderMath.computeReconnectBackoffMs(3))
        assertEquals(6_000L, StreamRecorderMath.computeReconnectBackoffMs(4))
        assertEquals(8_000L, StreamRecorderMath.computeReconnectBackoffMs(9))

        assertEquals("ts", StreamRecorderMath.guessContainerExtension("https://a.com/live.m3u8?token=1"))
        assertEquals("mp4", StreamRecorderMath.guessContainerExtension("https://a.com/vod.mp4"))
        assertEquals("video/mp2t", StreamRecorderMath.mimeTypeForExtension("ts"))
        assertEquals("video/mp4", StreamRecorderMath.mimeTypeForExtension("mp4"))

        assertEquals("00:09", StreamRecorderMath.formatDuration(9))
        assertEquals("12:34", StreamRecorderMath.formatDuration(754))
        assertEquals("1:02:03", StreamRecorderMath.formatDuration(3723))

        assertEquals("512 B", StreamRecorderMath.formatBytes(512))
        assertEquals("10 KB", StreamRecorderMath.formatBytes(10 * 1024))
        assertEquals("2.5 MB", StreamRecorderMath.formatBytes((2.5 * 1024 * 1024).toLong()))
        assertEquals("1.5 GB", StreamRecorderMath.formatBytes((1.5 * 1024 * 1024 * 1024).toLong()))
    }

    @Test
    fun hexToBytes16_decodesExplicitHexAndSequenceFallback() {
        val explicit = StreamRecorderMath.hexToBytes16("0x01", 0L)
        val expectedExplicit = ByteArray(16)
        expectedExplicit[15] = 0x01
        assertArrayEquals(expectedExplicit, explicit)

        val fallback = StreamRecorderMath.hexToBytes16("", 0x0102L)
        assertNotNull(fallback)
        assertEquals(16, fallback.size)
        assertEquals(0x01.toByte(), fallback[14])
        assertEquals(0x02.toByte(), fallback[15])
    }
}
