package com.chaya.app.platform

import com.chaya.app.SharedFixtures
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FormatSelectorTest {

    private lateinit var originalLocale: Locale

    @Before
    fun fixLocale() {
        // File sizes are formatted with the default locale; pin it so "48.0 MB" is "48.0 MB" everywhere.
        originalLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
    }

    @After
    fun restoreLocale() = Locale.setDefault(originalLocale)

    @Test
    fun `ready-made files come best first and end with audio only`() {
        val media = media(
            complete("18", 640, 360),
            complete("22", 1280, 720),
            audio("140", ext = "m4a", abr = 129.0),
        )

        val choices = FormatSelector.choices(media, canMerge = false)

        assertEquals(listOf("720p", "360p", "Audio only"), choices.map { it.label })
        assertEquals(listOf(720, 360, null), choices.map { it.quality })
        assertEquals(listOf(false, false, true), choices.map { it.isAudioOnly })
    }

    @Test
    fun `qualities that exist only as separate tracks are hidden while merging is unavailable`() {
        val media = media(
            complete("18", 640, 360),
            pictureOnly("137", 1920, 1080, vcodec = "avc1.640028"),
            audio("140", ext = "m4a"),
        )

        val choices = FormatSelector.choices(media, canMerge = false)

        assertEquals(listOf("360p", "Audio only"), choices.map { it.label })
    }

    @Test
    fun `separate picture and sound are paired once merging is available`() {
        val media = media(
            complete("18", 640, 360),
            pictureOnly("137", 1920, 1080, vcodec = "avc1.640028", size = 40_000_000),
            audio("140", ext = "m4a", size = 3_000_000),
        )

        val hd = FormatSelector.choices(media, canMerge = true).first()

        assertEquals("1080p", hd.label)
        assertTrue(hd.needsMerge)
        assertEquals("137", hd.file.id)
        assertEquals("140", hd.audioToMerge?.id)
        assertEquals(43_000_000L, hd.sizeBytes)
    }

    @Test
    fun `for a merge the MP4 H264 picture beats WebM and AV1 at the same quality`() {
        val media = media(
            pictureOnly("248", 1920, 1080, ext = "webm", vcodec = "vp9", tbr = 2500.0),
            pictureOnly("399", 1920, 1080, vcodec = "av01.0.08M.08", tbr = 1800.0),
            pictureOnly("137", 1920, 1080, vcodec = "avc1.640028", tbr = 4000.0),
            audio("140", ext = "m4a"),
        )

        val hd = FormatSelector.choices(media, canMerge = true).first()

        assertEquals("137", hd.file.id)
    }

    @Test
    fun `a WebM-only quality is not offered for merging`() {
        val media = media(
            pictureOnly("248", 1920, 1080, ext = "webm", vcodec = "vp9"),
            audio("140", ext = "m4a"),
        )

        val choices = FormatSelector.choices(media, canMerge = true)

        assertEquals(listOf("Audio only"), choices.map { it.label })
    }

    @Test
    fun `sound that joins to MP4 without re-encoding wins over WebM sound`() {
        val media = media(
            pictureOnly("137", 1920, 1080, vcodec = "avc1.640028"),
            audio("251", ext = "webm", abr = 160.0),
            audio("140", ext = "m4a", abr = 129.0),
        )

        val choices = FormatSelector.choices(media, canMerge = true)

        assertEquals("140", choices.first().audioToMerge?.id)
        assertEquals("140", choices.last().file.id)
    }

    @Test
    fun `sound that cannot join an MP4 is not paired with a picture`() {
        val media = media(
            pictureOnly("137", 1920, 1080, vcodec = "avc1.640028"),
            audio("251", ext = "webm", abr = 160.0),
        )

        val choices = FormatSelector.choices(media, canMerge = true)

        // The WebM sound is still offered on its own.
        assertEquals(listOf("Audio only"), choices.map { it.label })
        assertEquals("251", choices.single().file.id)
    }

    @Test
    fun `the original-language sound beats a dub whatever the bitrate`() {
        val media = media(
            pictureOnly("137", 1920, 1080, vcodec = "avc1.640028"),
            audio("140-1", ext = "m4a", abr = 129.0, languagePreference = -1), // a dub
            audio("140-0", ext = "m4a", abr = 48.0, languagePreference = 10), // the original
        )

        val choices = FormatSelector.choices(media, canMerge = true)

        assertEquals("140-0", choices.first().audioToMerge?.id)
        assertEquals("140-0", choices.last().file.id)
    }

    @Test
    fun `plain sound is chosen over its loudness-compressed copy`() {
        val media = media(
            audio("140-drc", ext = "m4a", abr = 130.0, note = "medium, DRC"),
            audio("140", ext = "m4a", abr = 129.0, note = "medium"),
        )

        assertEquals("140", FormatSelector.choices(media, canMerge = false).single().file.id)
    }

    @Test
    fun `a loudness-compressed copy is recognized by its id even without a note`() {
        val media = media(
            audio("251-drc", ext = "m4a", abr = 200.0),
            audio("251", ext = "m4a", abr = 100.0),
        )

        assertEquals("251", FormatSelector.choices(media, canMerge = false).single().file.id)
    }

    @Test
    fun `SDR is chosen over HDR at the same quality`() {
        val ready = media(
            complete("hdr", 1920, 1080, tbr = 9000.0, dynamicRange = "HDR10"),
            complete("sdr", 1920, 1080, tbr = 4000.0, dynamicRange = "SDR"),
        )
        val pair = media(
            pictureOnly("av1-hdr", 1920, 1080, vcodec = "av01.0.12M.10", tbr = 5000.0, dynamicRange = "HDR10"),
            pictureOnly("av1-sdr", 1920, 1080, vcodec = "av01.0.08M.08", tbr = 3000.0, dynamicRange = "SDR"),
            audio("140", ext = "m4a"),
        )

        assertEquals("sdr", FormatSelector.choices(ready, canMerge = false).single().file.id)
        assertEquals("av1-sdr", FormatSelector.choices(pair, canMerge = true).first().file.id)
    }

    @Test
    fun `HDR is still offered when it is the only picture at that quality`() {
        val media = media(complete("hdr", 1920, 1080, dynamicRange = "HDR10"))

        assertEquals("hdr", FormatSelector.choices(media, canMerge = false).single().file.id)
    }

    @Test
    fun `only pictures the app can join are paired with sound`() {
        val media = media(
            pictureOnly("h264-1080", 1920, 1080, vcodec = "avc1.640028"),
            pictureOnly("av1-2160", 3840, 2160, vcodec = "av01.0.12M.08"),
            pictureOnly("h264-720", 1280, 720, vcodec = "avc1.4d401f"),
            audio("140", ext = "m4a"),
        )

        val choices = FormatSelector.choices(media) { it.videoCodec?.startsWith("avc") == true }

        assertEquals(listOf("1080p", "720p", "Audio only"), choices.map { it.label })
    }

    @Test
    fun `a ready-made file beats a merge at the same quality`() {
        val media = media(
            complete("22", 1280, 720),
            pictureOnly("136", 1280, 720, vcodec = "avc1.4d401f"),
            audio("140", ext = "m4a"),
        )

        val choice = FormatSelector.choices(media, canMerge = true).first()

        assertEquals("22", choice.file.id)
        assertFalse(choice.needsMerge)
    }

    @Test
    fun `a streaming manifest is offered when nothing else reaches that quality`() {
        val media = media(
            complete("18", 640, 360),
            stream("hls-1080", 1920, 1080),
        )

        val choices = FormatSelector.choices(media, canMerge = false)

        assertEquals(listOf("1080p", "360p"), choices.map { it.label })
        assertEquals("hls-1080", choices.first().file.id)
        assertFalse(choices.first().file.isDirectFile)
        assertFalse(choices.first().needsMerge)
    }

    @Test
    fun `a merge of direct files beats a streaming manifest at the same quality`() {
        val media = media(
            stream("hls-1080", 1920, 1080),
            pictureOnly("137", 1920, 1080, vcodec = "avc1.640028"),
            audio("140", ext = "m4a"),
        )

        assertEquals("137", FormatSelector.choices(media, canMerge = true).first().file.id)
        assertEquals("hls-1080", FormatSelector.choices(media, canMerge = false).first().file.id)
    }

    @Test
    fun `a streaming manifest without sound is not offered`() {
        val media = media(stream("hls-v", 1280, 720, acodec = "none"))

        assertTrue(FormatSelector.choices(media, canMerge = true).isEmpty())
    }

    @Test
    fun `vertical videos are named by their shorter side`() {
        val media = media(
            complete("h264_540p", 576, 1024),
            complete("bytevc1_1080p", 1080, 1920),
        )

        assertEquals(listOf("1080p", "576p"), FormatSelector.choices(media, canMerge = false).map { it.label })
    }

    @Test
    fun `files with unknown codecs are complete files, as simple sites report them`() {
        val media = media(
            unknownCodecs("http-632", 640, 360),
            unknownCodecs("http-2176", 1280, 720),
        )

        val choices = FormatSelector.choices(media, canMerge = false)

        assertEquals(listOf("720p", "360p"), choices.map { it.label })
        assertTrue(choices.none { it.isAudioOnly })
    }

    @Test
    fun `a high frame rate is part of the label`() {
        val media = media(
            complete("fast", 1920, 1080, fps = 60.0),
            complete("normal", 1280, 720, fps = 30.0),
            complete("unknown", 640, 360, fps = null),
        )

        assertEquals(listOf("1080p60", "720p", "360p"), FormatSelector.choices(media, canMerge = false).map { it.label })
    }

    @Test
    fun `several files at one quality give a single choice, preferring MP4 then bitrate`() {
        val media = media(
            complete("web", 1280, 720, ext = "webm", tbr = 3000.0),
            complete("mp4-low", 1280, 720, tbr = 1000.0),
            complete("mp4-high", 1280, 720, tbr = 2000.0),
        )

        val choices = FormatSelector.choices(media, canMerge = false)

        assertEquals(1, choices.size)
        assertEquals("mp4-high", choices.single().file.id)
    }

    @Test
    fun `live broadcasts offer nothing`() {
        val media = media(complete("live", 1280, 720), live = true)

        assertTrue(FormatSelector.choices(media, canMerge = true).isEmpty())
    }

    @Test
    fun `storyboards are never offered`() {
        val media = media(
            PlatformFormatFixtures.format(id = "sb0", ext = "mhtml", vcodec = "none", acodec = "none", width = 48, height = 27),
        )

        assertTrue(FormatSelector.choices(media, canMerge = true).isEmpty())
    }

    @Test
    fun `a bare video link with no picture size is offered as plain Video`() {
        val media = media(complete("direct", null, null, size = 2_048))

        val choices = FormatSelector.choices(media, canMerge = false)

        assertEquals(listOf("Video"), choices.map { it.label })
        assertNull(choices.single().quality)
        assertFalse(choices.single().isAudioOnly)
        assertEquals("direct", choices.single().file.id)
        assertEquals("MP4 · ≈ 2.0 KB", choices.single().detail)
    }

    @Test
    fun `files with no picture size are left out once sized qualities exist`() {
        val media = media(complete("sized", 1280, 720), complete("unsized", null, null))

        assertEquals(listOf("720p"), FormatSelector.choices(media, canMerge = false).map { it.label })
    }

    @Test
    fun `of several bare files the MP4 with the higher bitrate is the one offered`() {
        val media = media(
            complete("web", null, null, ext = "webm", tbr = 5000.0),
            complete("mp4-low", null, null, tbr = 500.0),
            complete("mp4-high", null, null, tbr = 900.0),
        )

        assertEquals("mp4-high", FormatSelector.choices(media, canMerge = false).single().file.id)
    }

    @Test
    fun `a bare audio link with no codec named is offered as audio only`() {
        val media = media(
            PlatformFormatFixtures.format(id = "mp3", ext = "mp3", vcodec = "none", acodec = null),
        )

        val choices = FormatSelector.choices(media, canMerge = false)

        assertEquals(listOf("Audio only"), choices.map { it.label })
        assertTrue(choices.single().isAudioOnly)
    }

    @Test
    fun `a bare video and a bare audio file are both offered`() {
        val media = media(
            complete("clip", null, null),
            PlatformFormatFixtures.format(id = "song", ext = "m4a", vcodec = "none", acodec = "mp4a.40.2"),
        )

        assertEquals(listOf("Video", "Audio only"), FormatSelector.choices(media, canMerge = false).map { it.label })
    }

    @Test
    fun `a page with only sound offers audio only`() {
        val media = media(audio("a1", ext = "m4a"), audio("a2", ext = "webm", abr = 200.0))

        val choices = FormatSelector.choices(media, canMerge = false)

        assertEquals(listOf("Audio only"), choices.map { it.label })
        assertNull(choices.single().quality)
        assertEquals("a1", choices.single().file.id)
    }

    @Test
    fun `nothing found gives no choices`() {
        assertTrue(FormatSelector.choices(media(), canMerge = true).isEmpty())
    }

    @Test
    fun `details give the container and the size when known`() {
        val media = media(
            complete("sized", 1280, 720, size = 50_331_648),
            complete("unsized", 640, 360),
            audio("a", ext = "m4a", size = 4_194_304),
        )

        val details = FormatSelector.choices(media, canMerge = false).map { it.detail }

        assertEquals(listOf("MP4 · ≈ 48.0 MB", "MP4", "M4A · ≈ 4.0 MB"), details)
    }

    @Test
    fun `a merged choice shows both pieces in its size`() {
        val media = media(
            pictureOnly("137", 1920, 1080, vcodec = "avc1.640028", size = 31_457_280),
            audio("140", ext = "m4a", size = 3_145_728),
        )

        assertEquals("MP4 · ≈ 33.0 MB", FormatSelector.choices(media, canMerge = true).first().detail)
    }

    @Test
    fun `an unknown audio size does not shrink the total below the picture`() {
        val media = media(
            pictureOnly("137", 1920, 1080, vcodec = "avc1.640028", size = 20_971_520),
            audio("140", ext = "m4a", size = null),
        )

        assertEquals(20_971_520L, FormatSelector.choices(media, canMerge = true).first().sizeBytes)
    }

    @Test
    fun `1440p and 2160p AV1 MP4, HEVC MP4, and VP9 WebM are offered while 1080p still prefers H264 MP4`() {
        val media = media(
            pictureOnly("401", 3840, 2160, ext = "mp4", vcodec = "av01.0.12M.08", size = 100_000_000),
            pictureOnly("313", 3840, 2160, ext = "webm", vcodec = "vp9", size = 120_000_000),
            pictureOnly("271", 2560, 1440, ext = "webm", vcodec = "vp09.00.50.08", size = 60_000_000),
            pictureOnly("hevc-1080", 1920, 1080, ext = "mp4", vcodec = "hvc1.1.6.L93.B0", tbr = 6000.0),
            pictureOnly("399", 1920, 1080, ext = "mp4", vcodec = "av01.0.08M.08", tbr = 5000.0),
            pictureOnly("137", 1920, 1080, ext = "mp4", vcodec = "avc1.640028", tbr = 4000.0, size = 30_000_000),
            audio("140", ext = "m4a", abr = 129.0, size = 3_000_000),
            PlatformFormatFixtures.format(
                id = "251", ext = "webm", vcodec = "none", acodec = "opus", abr = 160.0, size = 4_000_000,
            ),
        )

        val choices = FormatSelector.choices(media) { com.chaya.app.download.Mp4Merger.canJoinPicture(it.videoCodec) }

        assertEquals(listOf("2160p", "1440p", "1080p", "Audio only"), choices.map { it.label })

        val uhd = choices[0]
        assertEquals("401", uhd.file.id)
        assertEquals("140", uhd.audioToMerge?.id)
        assertEquals("mp4", uhd.savedAs)
        assertTrue("expected MP4 detail: ${uhd.detail}", uhd.detail.startsWith("MP4 · "))

        val qhd = choices[1]
        assertEquals("271", qhd.file.id)
        assertEquals("251", qhd.audioToMerge?.id)
        assertEquals("webm", qhd.savedAs)
        assertTrue("expected WebM detail: ${qhd.detail}", qhd.detail.startsWith("WebM · "))
        assertEquals(64_000_000L, qhd.sizeBytes)

        val fhd = choices[2]
        assertEquals("137", fhd.file.id)
        assertEquals("140", fhd.audioToMerge?.id)
        assertEquals("mp4", fhd.savedAs)

        // Default selection remains capped at 1080p.
        assertEquals(2, firstPick(choices))
    }

    @Test
    fun `HEVC MP4 is offered at 2160p with AAC audio when no H264 exists`() {
        val media = media(
            pictureOnly("hevc-2160", 3840, 2160, ext = "mp4", vcodec = "hev1.1.6.L150.B0", size = 80_000_000),
            audio("140", ext = "m4a", size = 3_000_000),
        )

        val choices = FormatSelector.choices(media) { com.chaya.app.download.Mp4Merger.canJoinPicture(it.videoCodec) }

        assertEquals(listOf("2160p", "Audio only"), choices.map { it.label })
        assertEquals("hevc-2160", choices.first().file.id)
        assertEquals("140", choices.first().audioToMerge?.id)
        assertEquals("mp4", choices.first().savedAs)
    }

    @Test
    fun `VP9 WebM pairs with Vorbis audio when Opus is absent`() {
        val media = media(
            pictureOnly("313", 3840, 2160, ext = "webm", vcodec = "vp9", size = 104_857_600),
            PlatformFormatFixtures.format(
                id = "171", ext = "webm", vcodec = "none", acodec = "vorbis", abr = 128.0, size = 2_097_152,
            ),
        )

        val choices = FormatSelector.choices(media) { com.chaya.app.download.Mp4Merger.canJoinPicture(it.videoCodec) }

        assertEquals(listOf("2160p", "Audio only"), choices.map { it.label })
        assertEquals("313", choices.first().file.id)
        assertEquals("171", choices.first().audioToMerge?.id)
        assertEquals("WebM · ≈ 102.0 MB", choices.first().detail)
    }

    @Test
    fun `savable streams report normalized container labels while unsavable DASH preserves raw ext`() {
        val hlsTs = PlatformFormatFixtures.format(
            id = "hls-ts", ext = "ts", protocol = "m3u8_native", width = 1920, height = 1080,
            vcodec = "avc1.640028", acodec = "mp4a.40.2", url = "https://cdn.example/hls/index.m3u8",
        )
        val hlsChoice = FormatSelector.choices(media(hlsTs), canMerge = false).single()
        assertEquals("mp4", hlsChoice.savedAs)
        assertEquals("MP4", hlsChoice.detail)

        val audioStream = PlatformChoice(
            label = "Audio only",
            detail = "",
            quality = null,
            file = PlatformFormatFixtures.format(
                id = "hls-audio", ext = "ts", protocol = "m3u8_native",
                vcodec = "none", acodec = "mp4a.40.2", url = "https://cdn.example/audio/index.m3u8",
            ),
            audioToMerge = null,
            isAudioOnly = true,
        )
        assertEquals("m4a", audioStream.savedAs)

        val unsavableDash = PlatformFormatFixtures.format(
            id = "dash-raw", ext = "m4v", protocol = "http_dash_segments", width = 1280, height = 720,
            vcodec = "avc1.4d401f", acodec = "mp4a.40.2", url = "https://cdn.example/manifest.mpd",
        )
        val dashChoice = FormatSelector.choices(media(unsavableDash), canMerge = false).single()
        assertEquals("dash-raw", dashChoice.file.id)
        assertEquals("m4v", dashChoice.savedAs)
        assertEquals("M4V", dashChoice.detail)
    }

    @Test
    fun `savable streams beat WebM merge and unsavable DASH is last resort`() {
        val unsavableDash = PlatformFormatFixtures.format(
            id = "dash-1080", ext = "mp4", protocol = "http_dash_segments", width = 1920, height = 1080,
            vcodec = "avc1.640028", acodec = "mp4a.40.2", tbr = 8000.0, url = "https://cdn.example/manifest.mpd",
        )
        val hls = stream("hls-1080", 1920, 1080)
        val vp9 = pictureOnly("248", 1920, 1080, ext = "webm", vcodec = "vp9")
        val opus = PlatformFormatFixtures.format(
            id = "251", ext = "webm", vcodec = "none", acodec = "opus", abr = 160.0,
        )

        // Savable HLS beats both unsavable DASH and VP9 WebM merge.
        assertEquals("hls-1080", FormatSelector.choices(media(unsavableDash, hls, vp9, opus), canMerge = true).first().file.id)

        // Savable DASH with listed fragments also beats unsavable DASH and VP9 WebM merge.
        val listedDash = PlatformFormatFixtures.format(
            id = "dash-listed", ext = "m4v", protocol = "http_dash_segments", width = 1920, height = 1080,
            vcodec = "avc1.640028", acodec = "mp4a.40.2", url = "https://cdn.example/manifest.mpd",
            fragments = listOf("https://cdn.example/init.mp4", "https://cdn.example/1.m4s"),
        )
        val listedChoice = FormatSelector.choices(media(unsavableDash, listedDash, vp9, opus), canMerge = true).first()
        assertEquals("dash-listed", listedChoice.file.id)
        assertEquals("mp4", listedChoice.savedAs)

        // Savable WebM stream normalizes savedAs to "webm".
        val webmStreamChoice = PlatformChoice(
            label = "720p",
            detail = "",
            quality = 720,
            file = PlatformFormatFixtures.format(
                id = "webm-dash", ext = "mkv", protocol = "http_dash_segments", width = 1280, height = 720,
                vcodec = "vp9", acodec = "opus", url = "https://cdn.example/manifest.mpd",
                fragments = listOf("https://cdn.example/init.webm"),
            ),
            audioToMerge = null,
            isAudioOnly = false,
        )
        assertEquals("webm", webmStreamChoice.savedAs)

        // Without a savable stream, joinable VP9 WebM beats unsavable DASH.
        val webmWins = FormatSelector.choices(media(unsavableDash, vp9, opus), canMerge = true).first()
        assertEquals("248", webmWins.file.id)
        assertEquals("251", webmWins.audioToMerge?.id)

        // When nothing else exists, unsavable DASH is still offered as last resort.
        val lastResort = FormatSelector.choices(media(unsavableDash), canMerge = true).single()
        assertEquals("dash-1080", lastResort.file.id)
    }

    @Test
    fun `VP9 in MP4 routes to WebM and omits quality without WebM audio, and uppercase extensions match`() {
        val vp9InMp4 = pictureOnly("vp9-mp4", 2560, 1440, ext = "mp4", vcodec = "vp09.00.50.08")
        val opus = PlatformFormatFixtures.format(
            id = "251", ext = "webm", vcodec = "none", acodec = "opus", abr = 160.0,
        )
        val m4a = audio("140", ext = "m4a")

        val routed = FormatSelector.choices(media(vp9InMp4, opus, m4a), canMerge = true)
        assertEquals(listOf("1440p", "Audio only"), routed.map { it.label })
        assertEquals("vp9-mp4", routed.first().file.id)
        assertEquals("251", routed.first().audioToMerge?.id)
        assertEquals("webm", routed.first().savedAs)

        // Without Opus/Vorbis audio, VP9-in-MP4 is omitted rather than paired with M4A.
        assertEquals(listOf("Audio only"), FormatSelector.choices(media(vp9InMp4, m4a), canMerge = true).map { it.label })

        // Uppercase MP4/M4A/AVC1 metadata matches case-insensitively.
        val avcUpper = pictureOnly("avc-up", 1920, 1080, ext = "MP4", vcodec = "AVC1.640028")
        val m4aUpper = audio("140-up", ext = "M4A")
        val upper = FormatSelector.choices(media(avcUpper, m4aUpper), canMerge = true)
        assertEquals(listOf("1080p", "Audio only"), upper.map { it.label })
        assertEquals("avc-up", upper.first().file.id)
        assertEquals("140-up", upper.first().audioToMerge?.id)
        assertEquals("mp4", upper.first().savedAs)
    }

    @Test
    fun `MP4 merge and audio-only prefer AAC M4A over higher-bitrate surround or Opus M4A tracks`() {
        val picture = pictureOnly("137", 1920, 1080, vcodec = "avc1.640028")
        val aac = audio("140", ext = "m4a", abr = 129.0, acodec = "mp4a.40.2")
        val surroundTracks = listOf(
            audio("328", ext = "m4a", abr = 384.0, acodec = "ec-3"),
            audio("327", ext = "m4a", abr = 384.0, acodec = "ac-3"),
            audio("326", ext = "m4a", abr = 512.0, acodec = "dtse"),
            audio("325", ext = "m4a", abr = 256.0, acodec = "opus"),
            audio("324", ext = "m4a", abr = 384.0, acodec = "mp4a.a6"),
        )

        val choices = FormatSelector.choices(media(*(listOf(picture, aac) + surroundTracks).toTypedArray()), canMerge = true)

        assertEquals(listOf("1080p", "Audio only"), choices.map { it.label })
        assertEquals("140", choices.first().audioToMerge?.id)
        assertEquals("140", choices.last().file.id)

        // When only surround or Opus M4A tracks exist, MP4 video is not paired with incompatible audio.
        surroundTracks.forEach { incompatible ->
            val onlyIncompatible = FormatSelector.choices(media(picture, incompatible), canMerge = true)
            assertEquals("expected no MP4 merge for ${incompatible.audioCodec}", listOf("Audio only"), onlyIncompatible.map { it.label })
        }
    }

    @Test
    fun `missing or empty audioCodec on M4A and MP4 falls back to allowed and AAC variants match case-insensitively`() {
        val picture = pictureOnly("137", 1920, 1080, vcodec = "avc1.640028")

        val nullCodecM4a = PlatformFormatFixtures.format(id = "m4a-null", ext = "m4a", vcodec = "none", acodec = null)
        val emptyCodecMp4 = PlatformFormatFixtures.format(id = "mp4-empty", ext = "mp4", vcodec = "none", acodec = "")
        val nullCodecWebm = PlatformFormatFixtures.format(id = "webm-null", ext = "webm", vcodec = "none", acodec = null)

        assertEquals("m4a-null", FormatSelector.choices(media(picture, nullCodecM4a), canMerge = true).first().audioToMerge?.id)
        assertEquals("mp4-empty", FormatSelector.choices(media(picture, emptyCodecMp4), canMerge = true).first().audioToMerge?.id)
        assertEquals(listOf("Audio only"), FormatSelector.choices(media(picture, nullCodecWebm), canMerge = true).map { it.label })

        listOf("aac", "AAC", "aac.lc", "mp4a.40", "MP4A.40.2", "mp4a.40.5").forEach { codec ->
            val track = audio("aac-$codec", ext = "m4a", acodec = codec)
            assertEquals("expected $codec to fit MP4", "aac-$codec", FormatSelector.choices(media(picture, track), canMerge = true).first().audioToMerge?.id)
        }
    }

    @Test
    fun `unsized HLS and DASH streams with audio offer Video only when no sized video or direct file exists`() {
        val unsizedHls = PlatformFormatFixtures.format(
            id = "hls-master", ext = "ts", protocol = "m3u8_native",
            url = "https://cdn.example/master.m3u8", vcodec = "avc1.640028", acodec = "mp4a.40.2", tbr = 1500.0,
        )
        val unsizedDash = PlatformFormatFixtures.format(
            id = "dash-master", ext = "mp4", protocol = "http_dash_segments",
            url = "https://cdn.example/manifest.mpd", vcodec = "avc1.640028", acodec = "mp4a.40.2", tbr = 2500.0,
        )
        val silentHls = PlatformFormatFixtures.format(
            id = "hls-silent", ext = "ts", protocol = "m3u8_native",
            url = "https://cdn.example/silent.m3u8", vcodec = "avc1.640028", acodec = "none",
        )
        val silentDash = PlatformFormatFixtures.format(
            id = "dash-silent", ext = "mp4", protocol = "http_dash_segments",
            url = "https://cdn.example/silent.mpd", vcodec = "avc1.640028", acodec = "none",
        )

        val hlsOnly = FormatSelector.choices(media(unsizedHls), canMerge = false)
        assertEquals(listOf("Video"), hlsOnly.map { it.label })
        assertEquals("hls-master", hlsOnly.single().file.id)
        assertNull(hlsOnly.single().quality)
        assertEquals("mp4", hlsOnly.single().savedAs)
        assertEquals("MP4", hlsOnly.single().detail)

        val dashOnly = FormatSelector.choices(media(unsizedDash), canMerge = false)
        assertEquals(listOf("Video"), dashOnly.map { it.label })
        assertEquals("dash-master", dashOnly.single().file.id)
        assertNull(dashOnly.single().quality)
        assertEquals("mp4", dashOnly.single().savedAs)

        // Direct complete file beats unsized streams.
        val direct = complete("direct", null, null)
        assertEquals("direct", FormatSelector.choices(media(unsizedDash, unsizedHls, direct), canMerge = false).single().file.id)

        // Sized video suppresses unsized stream fallback.
        val withSized = FormatSelector.choices(media(complete("720", 1280, 720), unsizedHls, unsizedDash), canMerge = false)
        assertEquals(listOf("720p"), withSized.map { it.label })

        // Silent unsized streams and live streams are rejected.
        assertTrue(FormatSelector.choices(media(silentHls, silentDash), canMerge = true).isEmpty())
        assertTrue(FormatSelector.choices(media(unsizedHls, live = true), canMerge = true).isEmpty())
    }

    @Test
    fun `audio-only HLS stream falls back to Audio only with M4A detail and never pairs with direct picture`() {
        val hlsAudioLow = PlatformFormatFixtures.format(
            id = "hls-a-low", ext = "ts", protocol = "m3u8_native",
            url = "https://cdn.example/audio-low.m3u8", vcodec = "none", acodec = "mp4a.40.2", abr = 64.0,
        )
        val hlsAudioHigh = PlatformFormatFixtures.format(
            id = "hls-a-high", ext = "ts", protocol = "m3u8_native",
            url = "https://cdn.example/audio-high.m3u8", vcodec = "none", acodec = "mp4a.40.2", abr = 128.0,
        )
        val picture = pictureOnly("137", 1920, 1080, vcodec = "avc1.640028")

        // Falls back to best audio-only HLS stream when no direct audio exists, with M4A detail.
        val audioOnly = FormatSelector.choices(media(hlsAudioLow, hlsAudioHigh), canMerge = false)
        assertEquals(listOf("Audio only"), audioOnly.map { it.label })
        assertEquals("hls-a-high", audioOnly.single().file.id)
        assertTrue(audioOnly.single().isAudioOnly)
        assertEquals("m4a", audioOnly.single().savedAs)
        assertEquals("M4A", audioOnly.single().detail)

        // Never pairs stream audio with a direct picture-only track.
        val pictureAndStreamAudio = FormatSelector.choices(media(picture, hlsAudioHigh), canMerge = true)
        assertEquals(listOf("Audio only"), pictureAndStreamAudio.map { it.label })
        assertEquals("hls-a-high", pictureAndStreamAudio.single().file.id)

        // Direct audio file takes precedence over audio-only HLS stream.
        val directAudio = audio("140", ext = "m4a", abr = 96.0)
        val directWins = FormatSelector.choices(media(hlsAudioHigh, directAudio), canMerge = false)
        assertEquals("140", directWins.single().file.id)
    }

    @Test
    fun `unsized stream fallback prefers savable HLS or listed-fragment DASH over higher-bitrate unsavable DASH`() {
        val unsavableDash = PlatformFormatFixtures.format(
            id = "dash-unsavable", ext = "mp4", protocol = "http_dash_segments",
            url = "https://cdn.example/manifest.mpd", vcodec = "avc1.640028", acodec = "mp4a.40.2", tbr = 3000.0,
        )
        val savableHls = PlatformFormatFixtures.format(
            id = "hls-savable", ext = "ts", protocol = "m3u8_native",
            url = "https://cdn.example/master.m3u8", vcodec = "avc1.640028", acodec = "mp4a.40.2", tbr = 1200.0,
        )
        val savableDash = PlatformFormatFixtures.format(
            id = "dash-listed", ext = "mp4", protocol = "http_dash_segments",
            url = "https://cdn.example/listed.mpd", vcodec = "avc1.640028", acodec = "mp4a.40.2", tbr = 1500.0,
            fragments = listOf("https://cdn.example/init.mp4", "https://cdn.example/1.m4s"),
        )

        val hlsVsDash = FormatSelector.choices(media(unsavableDash, savableHls), canMerge = false)
        assertEquals(listOf("Video"), hlsVsDash.map { it.label })
        assertEquals("hls-savable", hlsVsDash.single().file.id)

        val listedVsUnsavable = FormatSelector.choices(media(unsavableDash, savableDash), canMerge = false)
        assertEquals(listOf("Video"), listedVsUnsavable.map { it.label })
        assertEquals("dash-listed", listedVsUnsavable.single().file.id)

        // Unsavable unsized DASH alone still falls back as a last-resort Video choice.
        val unsavableAlone = FormatSelector.choices(media(unsavableDash), canMerge = false)
        assertEquals(listOf("Video"), unsavableAlone.map { it.label })
        assertEquals("dash-unsavable", unsavableAlone.single().file.id)
    }

    @Test
    fun `audio-only streams offer only savable streams and exclude unsavable DASH audio`() {
        val unsavableDashAudio = PlatformFormatFixtures.format(
            id = "dash-audio-unsavable", ext = "m4a", protocol = "http_dash_segments",
            url = "https://cdn.example/audio.mpd", vcodec = "none", acodec = "mp4a.40.2", abr = 256.0,
        )
        val savableHlsAudio = PlatformFormatFixtures.format(
            id = "hls-audio", ext = "ts", protocol = "m3u8_native",
            url = "https://cdn.example/audio.m3u8", vcodec = "none", acodec = "mp4a.40.2", abr = 96.0,
        )
        val savableDashAudio = PlatformFormatFixtures.format(
            id = "dash-audio-listed", ext = "m4a", protocol = "http_dash_segments",
            url = "https://cdn.example/listed-audio.mpd", vcodec = "none", acodec = "mp4a.40.2", abr = 128.0,
            fragments = listOf("https://cdn.example/a-init.mp4", "https://cdn.example/a-1.m4s"),
        )

        // Savable HLS audio beats higher-bitrate unsavable DASH audio.
        val hlsWins = FormatSelector.choices(media(unsavableDashAudio, savableHlsAudio), canMerge = false)
        assertEquals(listOf("Audio only"), hlsWins.map { it.label })
        assertEquals("hls-audio", hlsWins.single().file.id)

        // Savable listed-fragment DASH audio beats higher-bitrate unsavable DASH audio.
        val listedWins = FormatSelector.choices(media(unsavableDashAudio, savableDashAudio), canMerge = false)
        assertEquals(listOf("Audio only"), listedWins.map { it.label })
        assertEquals("dash-audio-listed", listedWins.single().file.id)

        // Unsavable DASH audio alone offers no choice.
        assertTrue(FormatSelector.choices(media(unsavableDashAudio), canMerge = false).isEmpty())
    }

    @Test
    fun `parsed parity fixture aligns choices and savedAs`() {
        val cases = SharedFixtures.load("media-parity.json").obj("format_selection")

        // Blank DASH fragments are unsavable: joinable VP9 WebM beats them.
        val dashVsWebm = PlatformMedia.parse(cases.obj("blank_dash_fragments_vs_webm").toJsonString())
        val picked = FormatSelector.choices(dashVsWebm, canMerge = true)
        assertEquals("248", picked.first().file.id)
        assertEquals("251", picked.first().audioToMerge?.id)
        assertEquals("webm", picked.first().savedAs)

        // Blank DASH fragments alone keep raw ext instead of normalizing to "mp4".
        val dashAlone = PlatformMedia.parse(cases.obj("blank_dash_fragments_alone").toJsonString())
        val aloneChoice = FormatSelector.choices(dashAlone, canMerge = false).single()
        assertEquals("dash-blank", aloneChoice.file.id)
        assertEquals("m4v", aloneChoice.savedAs)

        // Missing format_id on a -drc URL hashes instead of using the raw URL, so it is not penalized as DRC.
        val drcAudio = PlatformMedia.parse(cases.obj("missing_id_drc_url_audio").toJsonString())
        val audioChoice = FormatSelector.choices(drcAudio, canMerge = false).single()
        assertEquals("https://cdn.example/audio/251-drc", audioChoice.file.url)
        assertEquals("179609992", audioChoice.file.id)

        // Non-string dynamic_range (false) is ignored so the higher-bitrate SDR/unknown track wins.
        val dynamicRange = PlatformMedia.parse(cases.obj("non_string_dynamic_range").toJsonString())
        val drChoice = FormatSelector.choices(dynamicRange, canMerge = false).single()
        assertEquals("high", drChoice.file.id)
    }

    @Test
    fun `silent direct videos from shared fixtures are offered regardless of canMerge and resolve as Found`() =
        runBlocking {
            val cases = SharedFixtures.load("media-parity.json").obj("format_selection")

            // Instagram reel: 1080p MP4 SDR beats WebM and HDR, 720p follows, no Audio only, no merge.
            val ig = PlatformMedia.parse(cases.obj("silent_instagram_reel").toJsonString())
            for (canMerge in listOf(false, true)) {
                val picked = FormatSelector.choices(ig, canMerge = canMerge)
                assertEquals(listOf("1080p", "720p"), picked.map { it.label })
                assertEquals(listOf("ig-1080", "ig-720"), picked.map { it.file.id })
                assertTrue(picked.all { !it.needsMerge && !it.isAudioOnly })
                assertEquals("mp4", picked[0].savedAs)
                assertEquals("MP4 · ≈ 6.0 MB", picked[0].detail)
                assertEquals("MP4 · ≈ 3.0 MB", picked[1].detail)
            }
            val igLinks = PlatformLinks(scope = this, finder = LinkFinder { _, _ -> ig }, canJoin = { false })
            igLinks.look(ig.pageUrl!!, allowOther = true)
            val igState = withTimeout(5_000) {
                igLinks.state.first { it is LinkState.Found || it is LinkState.Failed }
            }
            assertTrue("expected Found for silent Instagram reel, got $igState", igState is LinkState.Found)
            assertEquals(listOf("1080p", "720p"), (igState as LinkState.Found).choices.map { it.label })

            // Imgur GIFV: single 720p direct MP4.
            val imgur = PlatformMedia.parse(cases.obj("silent_imgur_gifv").toJsonString())
            for (canMerge in listOf(false, true)) {
                val picked = FormatSelector.choices(imgur, canMerge = canMerge)
                assertEquals(listOf("720p"), picked.map { it.label })
                assertEquals(listOf("mp4"), picked.map { it.file.id })
                assertFalse(picked.single().needsMerge)
                assertEquals("mp4", picked.single().savedAs)
                assertEquals("MP4 · ≈ 2.0 MB", picked.single().detail)
            }
            val imgurLinks = PlatformLinks(scope = this, finder = LinkFinder { _, _ -> imgur }, canJoin = { false })
            imgurLinks.look(imgur.pageUrl!!, allowOther = true)
            val imgurState = withTimeout(5_000) {
                imgurLinks.state.first { it is LinkState.Found || it is LinkState.Failed }
            }
            assertTrue("expected Found for silent Imgur clip, got $imgurState", imgurState is LinkState.Found)

            // Reddit clip: offers direct 720p MP4 fallback while rejecting silent HLS/DASH manifests and storyboard.
            val reddit = PlatformMedia.parse(cases.obj("silent_reddit_clip").toJsonString())
            for (canMerge in listOf(false, true)) {
                val picked = FormatSelector.choices(reddit, canMerge = canMerge)
                assertEquals(listOf("720p"), picked.map { it.label })
                assertEquals(listOf("fallback-720"), picked.map { it.file.id })
                assertFalse(picked.single().needsMerge)
                assertEquals("mp4", picked.single().savedAs)
                assertEquals("MP4 · ≈ 4.0 MB", picked.single().detail)
            }
            val redditLinks = PlatformLinks(scope = this, finder = LinkFinder { _, _ -> reddit }, canJoin = { false })
            redditLinks.look(reddit.pageUrl!!, allowOther = true)
            val redditState = withTimeout(5_000) {
                redditLinks.state.first { it is LinkState.Found || it is LinkState.Failed }
            }
            assertTrue("expected Found for silent Reddit clip, got $redditState", redditState is LinkState.Found)
            assertEquals(listOf("720p"), (redditState as LinkState.Found).choices.map { it.label })

            // Unsized silent direct video: single "Video" choice ranked by byPreference (MP4 high bitrate wins).
            val unsized = PlatformMedia.parse(cases.obj("silent_unsized_direct_video").toJsonString())
            for (canMerge in listOf(false, true)) {
                val picked = FormatSelector.choices(unsized, canMerge = canMerge)
                assertEquals(listOf("Video"), picked.map { it.label })
                assertEquals(listOf("mp4-high"), picked.map { it.file.id })
                assertNull(picked.single().quality)
                assertFalse(picked.single().needsMerge)
                assertFalse(picked.single().isAudioOnly)
                assertEquals("mp4", picked.single().savedAs)
                assertEquals("MP4 · ≈ 1.0 MB", picked.single().detail)
            }
            val unsizedLinks = PlatformLinks(scope = this, finder = LinkFinder { _, _ -> unsized }, canJoin = { false })
            unsizedLinks.look(unsized.pageUrl!!, allowOther = true)
            val unsizedState = withTimeout(5_000) {
                unsizedLinks.state.first { it is LinkState.Found || it is LinkState.Failed }
            }
            assertTrue("expected Found for unsized silent video, got $unsizedState", unsizedState is LinkState.Found)
            assertEquals(listOf("Video"), (unsizedState as LinkState.Found).choices.map { it.label })
        }

    @Test
    fun `silent direct WebM keeps container and guards reject audio-present videos or silent streams`() {
        // Silent direct WebM keeps its WebM container and detail formatting.
        val silentWebm = media(
            pictureOnly("vp9-720", 1280, 720, ext = "webm", vcodec = "vp9", size = 2_097_152),
        )
        val webmChoices = FormatSelector.choices(silentWebm, canMerge = false)
        assertEquals(listOf("720p"), webmChoices.map { it.label })
        assertEquals("webm", webmChoices.single().savedAs)
        assertEquals("WebM · ≈ 2.0 MB", webmChoices.single().detail)
        assertFalse(webmChoices.single().needsMerge)

        // When any format has audio (muxed 360p, audio-only track, or audio-only stream), never offer silent video.
        val muxedPlusSilent = media(
            complete("18", 640, 360),
            pictureOnly("137", 1920, 1080, vcodec = "avc1.640028"),
        )
        assertEquals(listOf("360p"), FormatSelector.choices(muxedPlusSilent, canMerge = false).map { it.label })

        val unsizedSilentPlusAudio = media(
            PlatformFormatFixtures.format(id = "silent-unsized", vcodec = "avc1.640028", acodec = "none"),
            audio("140", ext = "m4a"),
        )
        assertEquals(listOf("Audio only"), FormatSelector.choices(unsizedSilentPlusAudio, canMerge = false).map { it.label })

        val silentPlusAudioStream = media(
            pictureOnly("137", 1920, 1080, vcodec = "avc1.640028"),
            PlatformFormatFixtures.format(
                id = "hls-audio", ext = "ts", protocol = "m3u8_native",
                url = "https://cdn.example/audio.m3u8", vcodec = "none", acodec = "mp4a.40.2",
            ),
        )
        assertEquals(listOf("Audio only"), FormatSelector.choices(silentPlusAudioStream, canMerge = false).map { it.label })

        // Silent HLS and DASH manifests (sized or unsized) are never offered even when no audio exists.
        val silentManifests = media(
            stream("hls-720", 1280, 720, acodec = "none"),
            PlatformFormatFixtures.format(
                id = "dash-720", ext = "mp4", protocol = "http_dash_segments", width = 1280, height = 720,
                url = "https://cdn.example/manifest.mpd", vcodec = "avc1.4d401f", acodec = "none",
                fragments = listOf("https://cdn.example/init.mp4"),
            ),
            PlatformFormatFixtures.format(
                id = "hls-unsized", ext = "ts", protocol = "m3u8_native",
                url = "https://cdn.example/master.m3u8", vcodec = "avc1.640028", acodec = "none",
            ),
        )
        assertTrue(FormatSelector.choices(silentManifests, canMerge = true).isEmpty())
    }

    @Test
    fun `TikTok clean H264 beats higher-bitrate bytevc2 and watermarked copies`() {
        val tiktok = PlatformMedia.parse(
            """{"media": {"title": "TikTok clip", "formats": [
              {"format_id": "bytevc2_720p_1800", "url": "https://cdn.example/b2.mp4", "ext": "mp4",
               "protocol": "https", "width": 720, "height": 1280, "vcodec": "bytevc2", "acodec": "mp4a.40.2",
               "tbr": 1800.0, "format_note": "UNPLAYABLE", "preference": -100},
              {"format_id": "download", "url": "https://cdn.example/wm.mp4", "ext": "mp4",
               "protocol": "https", "width": 720, "height": 1280, "vcodec": "avc1.64001f", "acodec": "mp4a.40.2",
               "tbr": 2200.0, "format_note": "watermarked", "preference": -2},
              {"format_id": "h264_720p_1200", "url": "https://cdn.example/clean.mp4", "ext": "mp4",
               "protocol": "https", "width": 720, "height": 1280, "vcodec": "avc1.64001f", "acodec": "mp4a.40.2",
               "tbr": 1200.0, "preference": -1}
            ]}}""",
        )

        val choices = FormatSelector.choices(tiktok, canMerge = false)
        assertEquals(listOf("720p"), choices.map { it.label })
        assertEquals(listOf("h264_720p_1200"), choices.map { it.file.id })
    }

    @Test
    fun `higher-resolution bytevc2 and UNPLAYABLE tiers are excluded before grouping and firstPick`() {
        val tiktok = PlatformMedia.parse(
            """{"media": {"title": "TikTok HD", "formats": [
              {"format_id": "bytevc2_1080p", "url": "https://cdn.example/b2-1080.mp4", "ext": "mp4",
               "protocol": "https", "width": 1080, "height": 1920, "vcodec": "bytevc2.0.1", "acodec": "mp4a.40.2",
               "tbr": 3500.0, "format_note": "UNPLAYABLE", "preference": -100},
              {"format_id": "unplayable_1440p", "url": "https://cdn.example/u-1440.mp4", "ext": "mp4",
               "protocol": "https", "width": 1440, "height": 2560, "vcodec": "avc1.640028", "acodec": "mp4a.40.2",
               "tbr": 5000.0, "format_note": "1440p, unplayable"},
              {"format_id": "h264_720p", "url": "https://cdn.example/clean-720.mp4", "ext": "mp4",
               "protocol": "https", "width": 720, "height": 1280, "vcodec": "avc1.64001f", "acodec": "mp4a.40.2",
               "tbr": 1200.0}
            ]}}""",
        )

        val choices = FormatSelector.choices(tiktok, canMerge = true)
        assertEquals(listOf("720p"), choices.map { it.label })
        assertEquals(listOf("h264_720p"), choices.map { it.file.id })
        assertEquals(0, firstPick(choices))
    }

    @Test
    fun `YouTube clean tracks beat higher-bitrate DAMAGED tracks across direct, merged, unsized, and audio`() {
        val direct = PlatformMedia.parse(
            """{"media": {"title": "YT direct", "formats": [
              {"format_id": "damaged-720", "url": "https://cdn.example/d720.mp4", "ext": "mp4",
               "protocol": "https", "width": 1280, "height": 720, "vcodec": "avc1.64001f", "acodec": "mp4a.40.2",
               "tbr": 3000.0, "format_note": "720p, DAMAGED", "preference": -10},
              {"format_id": "clean-720", "url": "https://cdn.example/c720.mp4", "ext": "mp4",
               "protocol": "https", "width": 1280, "height": 720, "vcodec": "avc1.64001f", "acodec": "mp4a.40.2",
               "tbr": 1000.0, "format_note": "720p"}
            ]}}""",
        )
        assertEquals(listOf("clean-720"), FormatSelector.choices(direct, canMerge = false).map { it.file.id })

        val merged = PlatformMedia.parse(
            """{"media": {"title": "YT merged", "formats": [
              {"format_id": "137-damaged", "url": "https://cdn.example/v-bad.mp4", "ext": "mp4",
               "protocol": "https", "width": 1920, "height": 1080, "vcodec": "avc1.640028", "acodec": "none",
               "tbr": 5000.0, "format_note": "1080p, DAMAGED", "preference": -10},
              {"format_id": "137-clean", "url": "https://cdn.example/v-ok.mp4", "ext": "mp4",
               "protocol": "https", "width": 1920, "height": 1080, "vcodec": "avc1.640028", "acodec": "none",
               "tbr": 2000.0, "format_note": "1080p", "preference": 0},
              {"format_id": "140-damaged", "url": "https://cdn.example/a-bad.m4a", "ext": "m4a",
               "protocol": "https", "vcodec": "none", "acodec": "mp4a.40.2",
               "abr": 256.0, "format_note": "medium, DAMAGED", "preference": -10},
              {"format_id": "140-clean", "url": "https://cdn.example/a-ok.m4a", "ext": "m4a",
               "protocol": "https", "vcodec": "none", "acodec": "mp4a.40.2",
               "abr": 128.0, "format_note": "medium"}
            ]}}""",
        )
        val mergedChoices = FormatSelector.choices(merged, canMerge = true)
        assertEquals(listOf("1080p", "Audio only"), mergedChoices.map { it.label })
        assertEquals("137-clean", mergedChoices[0].file.id)
        assertEquals("140-clean", mergedChoices[0].audioToMerge?.id)
        assertEquals("140-clean", mergedChoices[1].file.id)

        val unsized = PlatformMedia.parse(
            """{"media": {"title": "YT unsized", "formats": [
              {"format_id": "u-damaged", "url": "https://cdn.example/u-bad.mp4", "ext": "mp4",
               "protocol": "https", "vcodec": "avc1.64001f", "acodec": "mp4a.40.2",
               "tbr": 2500.0, "format_note": "DAMAGED", "preference": -10},
              {"format_id": "u-clean", "url": "https://cdn.example/u-ok.mp4", "ext": "mp4",
               "protocol": "https", "vcodec": "avc1.64001f", "acodec": "mp4a.40.2",
               "tbr": 800.0}
            ]}}""",
        )
        val unsizedChoices = FormatSelector.choices(unsized, canMerge = false)
        assertEquals(listOf("Video"), unsizedChoices.map { it.label })
        assertEquals(listOf("u-clean"), unsizedChoices.map { it.file.id })
    }

    @Test
    fun `watermarked and damaged copies remain available as fallback while all-unplayable yields NO_FORMAT`() =
        runBlocking {
            val onlyWatermarked = PlatformMedia.parse(
                """{"media": {"title": "Watermarked only", "formats": [
                  {"format_id": "download", "url": "https://cdn.example/wm.mp4", "ext": "mp4",
                   "protocol": "https", "width": 720, "height": 1280, "vcodec": "avc1.64001f", "acodec": "mp4a.40.2",
                   "tbr": 2200.0, "format_note": "watermarked", "preference": -2}
                ]}}""",
            )
            assertEquals(listOf("download"), FormatSelector.choices(onlyWatermarked, canMerge = false).map { it.file.id })

            val onlyDamaged = PlatformMedia.parse(
                """{"media": {"title": "Damaged only", "formats": [
                  {"format_id": "18-damaged", "url": "https://cdn.example/d.mp4", "ext": "mp4",
                   "protocol": "https", "width": 640, "height": 360, "vcodec": "avc1.42001E", "acodec": "mp4a.40.2",
                   "format_note": "360p, DAMAGED", "preference": -10}
                ]}}""",
            )
            assertEquals(listOf("18-damaged"), FormatSelector.choices(onlyDamaged, canMerge = false).map { it.file.id })

            val onlyUnplayable = PlatformMedia.parse(
                """{"media": {"title": "Unplayable only", "webpage_url": "https://www.tiktok.com/@u/video/1", "formats": [
                  {"format_id": "bytevc2_720p", "url": "https://cdn.example/b2.mp4", "ext": "mp4",
                   "protocol": "https", "width": 720, "height": 1280, "vcodec": "bytevc2", "acodec": "mp4a.40.2",
                   "format_note": "UNPLAYABLE", "preference": -100}
                ]}}""",
            )
            val emptyChoices = FormatSelector.choices(onlyUnplayable, canMerge = true)
            assertTrue(emptyChoices.isEmpty())
            assertEquals(-1, firstPick(emptyChoices))

            val links = PlatformLinks(scope = this, finder = LinkFinder { _, _ -> onlyUnplayable }, canJoin = { true })
            links.look(onlyUnplayable.pageUrl!!, allowOther = true)
            val state = withTimeout(5_000) {
                links.state.first { it is LinkState.Found || it is LinkState.Failed }
            }
            assertTrue("expected Failed(NO_FORMAT), got $state", state is LinkState.Failed)
            assertEquals(PlatformException.Kind.NO_FORMAT, (state as LinkState.Failed).problem.kind)
        }

    // region fixtures

    private fun media(vararg formats: PlatformFormat, live: Boolean = false) = PlatformMedia(
        id = "id",
        title = "Title",
        author = null,
        durationSeconds = null,
        thumbnailUrl = null,
        pageUrl = null,
        extractor = null,
        isLive = live,
        formats = formats.toList(),
    )

    /** A single file with picture and sound, like YouTube's format 18 or a TikTok download. */
    private fun complete(
        id: String,
        width: Int?,
        height: Int?,
        ext: String = "mp4",
        fps: Double? = null,
        tbr: Double? = null,
        size: Long? = null,
        dynamicRange: String? = null,
    ) = PlatformFormatFixtures.format(
        id = id, ext = ext, width = width, height = height, fps = fps, tbr = tbr, size = size,
        vcodec = "avc1.42001E", acodec = "mp4a.40.2", dynamicRange = dynamicRange,
    )

    private fun pictureOnly(
        id: String,
        width: Int,
        height: Int,
        ext: String = "mp4",
        vcodec: String,
        tbr: Double? = null,
        size: Long? = null,
        dynamicRange: String? = null,
    ) = PlatformFormatFixtures.format(
        id = id, ext = ext, width = width, height = height, tbr = tbr, size = size,
        vcodec = vcodec, acodec = "none", dynamicRange = dynamicRange,
    )

    private fun audio(
        id: String,
        ext: String,
        abr: Double? = null,
        size: Long? = null,
        note: String? = null,
        languagePreference: Int? = null,
        acodec: String? = "mp4a.40.2",
    ) = PlatformFormatFixtures.format(
        id = id, ext = ext, abr = abr, size = size, vcodec = "none", acodec = acodec,
        note = note, languagePreference = languagePreference,
    )

    private fun stream(id: String, width: Int, height: Int, acodec: String = "mp4a.40.2") =
        PlatformFormatFixtures.format(
            id = id, ext = "mp4", protocol = "m3u8_native", width = width, height = height,
            vcodec = "avc1.640028", acodec = acodec, url = "https://cdn.example/$id/index.m3u8",
        )

    private fun unknownCodecs(id: String, width: Int, height: Int) =
        PlatformFormatFixtures.format(id = id, ext = "mp4", width = width, height = height)

    // endregion
}

/** Builds a [PlatformFormat] with everything optional, for tests in this package. */
internal object PlatformFormatFixtures {
    fun format(
        id: String,
        ext: String? = "mp4",
        protocol: String? = "https",
        url: String = "https://cdn.example/$id",
        width: Int? = null,
        height: Int? = null,
        fps: Double? = null,
        vcodec: String? = null,
        acodec: String? = null,
        tbr: Double? = null,
        abr: Double? = null,
        size: Long? = null,
        note: String? = null,
        languagePreference: Int? = null,
        dynamicRange: String? = null,
        headers: Map<String, String> = emptyMap(),
        formatId: String? = null,
        exactSize: Long? = null,
        fragments: List<String> = emptyList(),
    ) = PlatformFormat(
        id = id,
        url = url,
        ext = ext,
        protocol = protocol,
        width = width,
        height = height,
        fps = fps,
        videoCodec = vcodec,
        audioCodec = acodec,
        bitrateKbps = tbr,
        audioBitrateKbps = abr,
        sizeBytes = size,
        note = note,
        language = null,
        headers = headers,
        languagePreference = languagePreference,
        dynamicRange = dynamicRange,
        formatId = formatId,
        exactSize = exactSize,
        fragments = fragments,
    )
}
