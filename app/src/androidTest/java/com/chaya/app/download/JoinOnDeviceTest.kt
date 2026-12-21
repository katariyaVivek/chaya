package com.chaya.app.download

import android.media.MediaFormat
import androidx.media3.common.MimeTypes
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaya.app.TestMedia
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs

/**
 * The real join, with the device's own media framework and Media3's Mp4Muxer: nothing here can run on a
 * plain JVM. The files are made on the spot with the device's encoders, so they are genuine H.264, HEVC,
 * AV1, VP9, AAC, and Opus.
 */
@RunWith(AndroidJUnit4::class)
class JoinOnDeviceTest {

    private lateinit var dir: File

    @Before
    fun makeWorkFolder() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        dir = File(context.cacheDir, "join-test").apply {
            deleteRecursively()
            mkdirs()
        }
    }

    @After
    fun removeWorkFolder() {
        dir.deleteRecursively()
    }

    @Test
    fun joiningAPictureAndASoundKeepsEverySampleOfBoth() {
        val picture = File(dir, "picture.mp4").also { TestMedia.pictureOnly(it) }
        val sound = File(dir, "sound.m4a").also { TestMedia.soundOnly(it) }
        val joined = File(dir, "joined.mp4")
        val pictureIn = TestMedia.inspect(picture)
        val soundIn = TestMedia.inspect(sound)
        // The generator itself must have worked, or the comparison below proves nothing.
        assertTrue("picture frames: ${pictureIn.times("video/").size}", pictureIn.times("video/").size in 25..TestMedia.VIDEO_FRAMES)
        assertTrue("sound frames: ${soundIn.times("audio/").size}", soundIn.times("audio/").size > 60)

        Mp4Merger().merge(picture, sound, joined, JoinContainer.MP4)

        val result = TestMedia.inspect(joined)
        assertEquals("tracks: ${result.mimeTypes}", 2, result.mimeTypes.size)
        assertTrue(result.mimeTypes.contains("video/avc"))
        assertTrue(result.mimeTypes.any { it.startsWith("audio/mp4a") })
        assertEquals(pictureIn.times("video/").size, result.times("video/").size)
        assertEquals(soundIn.times("audio/").size, result.times("audio/").size)
    }

    @Test
    fun timestampsSurviveTheJoinAndTheDurationIsRight() {
        val picture = File(dir, "picture.mp4").also { TestMedia.pictureOnly(it) }
        val sound = File(dir, "sound.m4a").also { TestMedia.soundOnly(it) }
        val joined = File(dir, "joined.mp4")

        Mp4Merger().merge(picture, sound, joined, JoinContainer.MP4)

        assertJoinPreservesTracksAndTiming(picture, sound, joined, expectedVideoMime = "video/avc", expectedAudioPrefix = "audio/mp4a")
    }

    @Test
    fun joiningHevcAndAacIntoMp4PreservesTracksTimestampsAndDuration() {
        assumeTrue("Device lacks an HEVC encoder", TestMedia.hasEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC))
        val picture = File(dir, "hevc.mp4").also {
            TestMedia.pictureOnly(it, mimeType = MediaFormat.MIMETYPE_VIDEO_HEVC, container = JoinContainer.MP4)
        }
        val sound = File(dir, "sound.m4a").also { TestMedia.soundOnly(it) }
        val joined = File(dir, "joined-hevc.mp4")

        Mp4Merger().merge(picture, sound, joined, JoinContainer.MP4)

        assertJoinPreservesTracksAndTiming(
            picture,
            sound,
            joined,
            expectedVideoMime = MediaFormat.MIMETYPE_VIDEO_HEVC,
            expectedAudioPrefix = "audio/mp4a",
        )
    }

    @Test
    fun joiningAv1AndAacIntoMp4PreservesTracksTimestampsAndDuration() {
        assumeTrue("Device lacks an AV1 encoder", TestMedia.hasEncoder(MimeTypes.VIDEO_AV1))
        val picture = File(dir, "av1.mp4").also {
            TestMedia.pictureOnly(it, mimeType = MimeTypes.VIDEO_AV1, container = JoinContainer.MP4)
        }
        val sound = File(dir, "sound.m4a").also { TestMedia.soundOnly(it) }
        val joined = File(dir, "joined-av1.mp4")

        Mp4Merger().merge(picture, sound, joined, JoinContainer.MP4)

        assertJoinPreservesTracksAndTiming(
            picture,
            sound,
            joined,
            expectedVideoMime = MimeTypes.VIDEO_AV1,
            expectedAudioPrefix = "audio/mp4a",
        )
    }

    @Test
    fun joiningVp9AndOpusIntoWebmPreservesTracksTimestampsAndDuration() {
        assumeTrue("Device lacks a VP9 encoder", TestMedia.hasEncoder(MediaFormat.MIMETYPE_VIDEO_VP9))
        assumeTrue("Device lacks an Opus encoder", TestMedia.hasEncoder(MediaFormat.MIMETYPE_AUDIO_OPUS))
        val picture = File(dir, "vp9.webm").also {
            TestMedia.pictureOnly(it, mimeType = MediaFormat.MIMETYPE_VIDEO_VP9, container = JoinContainer.WEBM)
        }
        val sound = File(dir, "opus.webm").also {
            TestMedia.soundOnly(
                it,
                sampleRate = 48_000,
                mimeType = MediaFormat.MIMETYPE_AUDIO_OPUS,
                container = JoinContainer.WEBM,
            )
        }
        val joined = File(dir, "joined.webm")

        Mp4Merger().merge(picture, sound, joined, JoinContainer.WEBM)

        assertJoinPreservesTracksAndTiming(
            picture,
            sound,
            joined,
            expectedVideoMime = MediaFormat.MIMETYPE_VIDEO_VP9,
            expectedAudioPrefix = MediaFormat.MIMETYPE_AUDIO_OPUS,
        )
    }

    @Test
    fun aSidewaysPictureStaysTheRightWayUp() {
        val picture = File(dir, "picture.mp4").also { TestMedia.pictureOnly(it, rotation = 90) }
        val sound = File(dir, "sound.m4a").also { TestMedia.soundOnly(it) }
        val joined = File(dir, "joined.mp4")
        assertEquals(90, TestMedia.inspect(picture).rotation)

        Mp4Merger().merge(picture, sound, joined, JoinContainer.MP4)

        assertEquals(90, TestMedia.inspect(joined).rotation)
    }

    @Test
    fun aFileWithoutAPictureCannotBeJoinedAndLeavesNothingBehind() {
        val sound = File(dir, "sound.m4a").also { TestMedia.soundOnly(it) }
        val joined = File(dir, "joined.mp4")

        assertThrows(CombineException::class.java) { Mp4Merger().merge(sound, sound, joined, JoinContainer.MP4) }

        assertFalse(joined.exists())
    }

    @Test
    fun aFileThatIsNotMediaCannotBeJoinedAndLeavesNothingBehind() {
        val junk = File(dir, "junk.mp4").apply { writeText("this is not a video") }
        val sound = File(dir, "sound.m4a").also { TestMedia.soundOnly(it) }
        val joined = File(dir, "joined.mp4")

        assertThrows(CombineException::class.java) { Mp4Merger().merge(junk, sound, joined, JoinContainer.MP4) }

        assertFalse(joined.exists())
    }

    @Test
    fun aWebmJoinFailureLeavesNothingBehind() {
        val junk = File(dir, "junk.webm").apply { writeText("this is not a webm video") }
        val sound = File(dir, "sound.m4a").also { TestMedia.soundOnly(it) }
        val joined = File(dir, "joined.webm")

        assertThrows(CombineException::class.java) { Mp4Merger().merge(junk, sound, joined, JoinContainer.WEBM) }

        assertFalse(joined.exists())
    }

    @Test
    fun nonAacAudioIsRejectedBeforeMp4MuxingAndLeavesNothingBehind() {
        assumeTrue("Device lacks an Opus encoder", TestMedia.hasEncoder(MediaFormat.MIMETYPE_AUDIO_OPUS))
        val picture = File(dir, "picture.mp4").also { TestMedia.pictureOnly(it) }
        val opusSound = File(dir, "opus.webm").also {
            TestMedia.soundOnly(
                it,
                sampleRate = 48_000,
                mimeType = MediaFormat.MIMETYPE_AUDIO_OPUS,
                container = JoinContainer.WEBM,
            )
        }
        val joined = File(dir, "joined-bad-audio.mp4")

        val error = assertThrows(CombineException::class.java) {
            Mp4Merger().merge(picture, opusSound, joined, JoinContainer.MP4)
        }

        assertTrue("expected audio/opus in '${error.message}'", error.message.orEmpty().contains(MediaFormat.MIMETYPE_AUDIO_OPUS))
        assertTrue("expected audio/mp4a-latm in '${error.message}'", error.message.orEmpty().contains(MediaFormat.MIMETYPE_AUDIO_AAC))
        assertFalse(joined.exists())
    }

    private fun assertJoinPreservesTracksAndTiming(
        picture: File,
        sound: File,
        joined: File,
        expectedVideoMime: String,
        expectedAudioPrefix: String,
    ) {
        val pictureBefore = TestMedia.inspect(picture)
        val soundBefore = TestMedia.inspect(sound)
        val after = TestMedia.inspect(joined)

        assertEquals("tracks: ${after.mimeTypes}", 2, after.mimeTypes.size)
        assertTrue("expected $expectedVideoMime in ${after.mimeTypes}", after.mimeTypes.contains(expectedVideoMime))
        assertTrue("expected $expectedAudioPrefix in ${after.mimeTypes}", after.mimeTypes.any { it.startsWith(expectedAudioPrefix) })
        assertEquals(pictureBefore.times("video/").size, after.times("video/").size)
        assertEquals(soundBefore.times("audio/").size, after.times("audio/").size)

        listOf("video/" to pictureBefore.times("video/"), "audio/" to soundBefore.times("audio/")).forEach { (kind, original) ->
            val times = after.times(kind)
            assertEquals("$kind in order", times.sorted(), times)
            assertTrue("$kind first: ${original.first()} vs ${times.first()}", abs(original.first() - times.first()) <= 1_000)
            assertTrue("$kind last: ${original.last()} vs ${times.last()}", abs(original.last() - times.last()) <= 1_000)
        }
        val duration = after.durationMs ?: error("The joined file has no duration")
        assertTrue("duration $duration ms", duration in 1_700..2_400)
    }
}
