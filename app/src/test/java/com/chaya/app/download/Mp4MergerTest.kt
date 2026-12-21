package com.chaya.app.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Which pictures the merger is trusted with and how target containers are selected. The joining itself
 * needs a real media framework and is checked on a device; what can be decided without one is which codecs
 * are offered at all.
 */
class Mp4MergerTest {

    @Test
    fun `H264, HEVC, and AV1 pictures can be joined into MP4`() {
        listOf(
            "avc1.640028",
            "avc1.4D400C",
            "avc3.640028",
            "AVC1.640028",
            "hvc1.1.6.L93.B0",
            "hev1.1.6.L93.B0",
            "HVC1.1.6.L93.B0",
            "av01.0.08M.08",
            "AV01.0.12M.10",
        ).forEach { codec ->
            assertTrue("expected MP4 joinable: $codec", Mp4Merger.canJoinMp4Picture(codec))
            assertTrue("expected joinable: $codec", Mp4Merger.canJoinPicture(codec))
            assertFalse("expected not WebM joinable: $codec", Mp4Merger.canJoinWebmPicture(codec))
        }
    }

    @Test
    fun `VP8 and VP9 pictures can be joined into WebM`() {
        listOf(
            "vp8",
            "VP8",
            "vp9",
            "vp09.00.40.08",
            "VP09.00.51.08",
        ).forEach { codec ->
            assertTrue("expected WebM joinable: $codec", Mp4Merger.canJoinWebmPicture(codec))
            assertTrue("expected joinable: $codec", Mp4Merger.canJoinPicture(codec))
            assertFalse("expected not MP4 joinable: $codec", Mp4Merger.canJoinMp4Picture(codec))
        }
    }

    @Test
    fun `an unknown or missing codec is not joined`() {
        listOf(null, "", "none", "theora", "mpeg4", "mp4v.20.8").forEach { codec ->
            assertFalse("expected rejected: $codec", Mp4Merger.canJoinPicture(codec))
            assertFalse("expected rejected MP4: $codec", Mp4Merger.canJoinMp4Picture(codec))
            assertFalse("expected rejected WebM: $codec", Mp4Merger.canJoinWebmPicture(codec))
        }
    }

    @Test
    fun `JoinContainer picks WebM for webm files and MP4 otherwise`() {
        assertEquals(JoinContainer.WEBM, JoinContainer.forFile(File("video (2160p).webm")))
        assertEquals(JoinContainer.WEBM, JoinContainer.forFile(File("video.WEBM")))
        assertEquals(JoinContainer.MP4, JoinContainer.forFile(File("video (2160p).mp4")))
        assertEquals(JoinContainer.MP4, JoinContainer.forFile(File("video.m4v")))
        assertEquals(JoinContainer.MP4, JoinContainer.forFile(File("video")))
    }

    @Test
    fun `AAC audio codecs can be joined into MP4`() {
        listOf(
            "aac",
            "AAC",
            "aac.lc",
            "AAC.2",
            "mp4a.40",
            "MP4A.40",
            "mp4a.40.2",
            "mp4a.40.5",
            "MP4A.40.29",
        ).forEach { codec ->
            assertTrue("expected MP4 audio joinable: $codec", Mp4Merger.canJoinMp4Audio(codec))
        }
    }

    @Test
    fun `surround, Opus, and unknown audio codecs are rejected for MP4 joining`() {
        listOf(
            null,
            "",
            "   ",
            "none",
            "ec-3",
            "EC-3",
            "ac-3",
            "ac3",
            "eac3",
            "dtse",
            "dts",
            "opus",
            "vorbis",
            "flac",
            "mp4a",
            "mp4a.a5",
            "mp4a.a6",
            "mp4a.402",
            "aacplus",
        ).forEach { codec ->
            assertFalse("expected MP4 audio rejected: $codec", Mp4Merger.canJoinMp4Audio(codec))
        }
    }

    @Test
    fun `pre-mux MP4 audio MIME guard accepts AAC and rejects non-AAC with CombineException`() {
        assertTrue(Mp4Merger.isMp4AudioMime("audio/mp4a-latm"))
        assertTrue(Mp4Merger.isMp4AudioMime("AUDIO/MP4A-LATM"))
        Mp4Merger.requireMp4AudioMime("audio/mp4a-latm")

        listOf("audio/eac3", "audio/ac3", "audio/vnd.dts", "audio/opus", "", null).forEach { mime ->
            assertFalse("expected MIME rejected: $mime", Mp4Merger.isMp4AudioMime(mime))
            val error = assertThrows(CombineException::class.java) {
                Mp4Merger.requireMp4AudioMime(mime)
            }
            val expectedLabel = mime ?: "unknown"
            assertTrue("expected '$expectedLabel' in '${error.message}'", error.message.orEmpty().contains(expectedLabel))
            assertTrue("expected 'audio/mp4a-latm' in '${error.message}'", error.message.orEmpty().contains("audio/mp4a-latm"))
        }
    }
}
