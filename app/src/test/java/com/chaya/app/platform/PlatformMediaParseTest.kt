package com.chaya.app.platform

import com.chaya.app.SharedFixtures
import com.chaya.app.subtitles.Chapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Reads the JSON the Python side returns, the way it is written by `chaya_engine/extract.py`. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlatformMediaParseTest {

    @Test
    fun `a video with its formats is read in full`() {
        val media = PlatformMedia.parse(FULL)

        assertEquals("dQw4w9WgXcQ", media.id)
        assertEquals("Never Gonna Give You Up", media.title)
        assertEquals("Rick Astley", media.author)
        assertEquals(213.0, media.durationSeconds)
        assertEquals("https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg", media.thumbnailUrl)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", media.pageUrl)
        assertEquals("Youtube", media.extractor)
        assertFalse(media.isLive)
        assertEquals(listOf("18", "140"), media.formats.map { it.id })
    }

    @Test
    fun `a format keeps its details`() {
        val video = PlatformMedia.parse(FULL).formats.first()

        assertEquals("https://rr1.googlevideo.com/videoplayback?id=18", video.url)
        assertEquals("mp4", video.ext)
        assertEquals("https", video.protocol)
        assertEquals(640, video.width)
        assertEquals(360, video.height)
        assertEquals(25.0, video.fps)
        assertEquals("avc1.42001E", video.videoCodec)
        assertEquals("mp4a.40.2", video.audioCodec)
        assertEquals(392.5, video.bitrateKbps)
        assertEquals(96.0, video.audioBitrateKbps)
        assertEquals("360p", video.note)
        assertEquals(
            mapOf("User-Agent" to "Mozilla/5.0", "Accept-Language" to "en-us,en;q=0.5"),
            video.headers,
        )
        assertEquals("SDR", video.dynamicRange)
        assertNull(video.languagePreference)
    }

    @Test
    fun `an audio track keeps its language rank`() {
        val audio = PlatformMedia.parse(FULL).formats.last()

        assertEquals("en", audio.language)
        assertEquals(5, audio.languagePreference)
        assertNull(audio.dynamicRange)
    }

    @Test
    fun `an approximate size is used when the exact one is unknown, and the exact one wins`() {
        val formats = PlatformMedia.parse(FULL).formats

        assertEquals(10_485_760L, formats[0].sizeBytes) // filesize null, filesize_approx given
        assertEquals(3_452_816L, formats[1].sizeBytes) // filesize given
    }

    @Test
    fun `missing and null fields stay missing instead of becoming the text null`() {
        val media = PlatformMedia.parse(
            """
            {"media": {"id": null, "title": null, "uploader": null, "channel": null, "duration": null,
              "thumbnail": null, "webpage_url": null, "extractor_key": null, "is_live": null,
              "formats": [{"format_id": null, "url": "https://cdn.example/clip.mp4", "ext": null,
                "vcodec": null, "acodec": null, "language": null,
                "http_headers": {"Referer": null, "User-Agent": "UA"}}]}}
            """.trimIndent(),
        )
        val format = media.formats.single()

        assertNull(media.id)
        assertEquals("Untitled", media.title)
        assertNull(media.author)
        assertNull(media.durationSeconds)
        assertNull(media.thumbnailUrl)
        assertNull(media.pageUrl)
        assertNull(media.extractor)
        assertFalse(media.isLive)
        assertNull(format.ext)
        assertNull(format.videoCodec)
        assertNull(format.audioCodec)
        assertNull(format.language)
        assertEquals(mapOf("User-Agent" to "UA"), format.headers)
        assertTrue(format.id.isNotBlank() && format.id != "null")
    }

    @Test
    fun `the channel stands in when there is no uploader`() {
        val media = PlatformMedia.parse("""{"media": {"title": "T", "channel": "The Channel", "formats": []}}""")

        assertEquals("The Channel", media.author)
    }

    @Test
    fun `a zero or negative duration means unknown`() {
        assertNull(PlatformMedia.parse("""{"media": {"title": "T", "duration": 0, "formats": []}}""").durationSeconds)
        assertNull(PlatformMedia.parse("""{"media": {"title": "T", "duration": -1, "formats": []}}""").durationSeconds)
    }

    @Test
    fun `formats without an address are skipped`() {
        val media = PlatformMedia.parse(
            """{"media": {"title": "T", "formats": [{"format_id": "sb0"}, {"format_id": "ok", "url": "https://cdn.example/a"}]}}""",
        )

        assertEquals(listOf("ok"), media.formats.map { it.id })
    }

    @Test
    fun `a missing format list is an empty one`() {
        assertTrue(PlatformMedia.parse("""{"media": {"title": "T"}}""").formats.isEmpty())
    }

    @Test
    fun `a live stream is flagged`() {
        assertTrue(PlatformMedia.parse("""{"media": {"title": "T", "is_live": true, "formats": []}}""").isLive)
        assertTrue(PlatformMedia.parse("""{"media": {"title": "T", "is_live": false, "live_status": "is_live", "formats": []}}""").isLive)
        assertTrue(PlatformMedia.parse("""{"media": {"title": "T", "is_live": false, "live_status": "is_upcoming", "formats": []}}""").isLive)
        assertTrue(PlatformMedia.parse("""{"media": {"title": "T", "live_status": "IS_UPCOMING", "formats": []}}""").isLive)
        assertFalse(PlatformMedia.parse("""{"media": {"title": "T", "is_live": false, "live_status": "was_live", "formats": []}}""").isLive)
        assertFalse(PlatformMedia.parse("""{"media": {"title": "T", "is_live": false, "live_status": "not_live", "formats": []}}""").isLive)
    }

    @Test
    fun `an engine error becomes an exception with its kind and detail`() {
        val failure = assertThrows(PlatformException::class.java) {
            PlatformMedia.parse("""{"error": {"kind": "bot_check", "detail": "Sign in to confirm you're not a bot"}}""")
        }

        assertEquals(PlatformException.Kind.BOT_CHECK, failure.kind)
        assertEquals("Sign in to confirm you're not a bot", failure.detail)
        assertEquals(PlatformException.Kind.BOT_CHECK.message, failure.message)
    }

    @Test
    fun `each engine error kind maps to its own kind, and unfamiliar ones to unknown`() {
        val expected = mapOf(
            "bot_check" to PlatformException.Kind.BOT_CHECK,
            "private" to PlatformException.Kind.PRIVATE,
            "needs_login" to PlatformException.Kind.NEEDS_LOGIN,
            "geo" to PlatformException.Kind.GEO,
            "unsupported" to PlatformException.Kind.UNSUPPORTED,
            "unavailable" to PlatformException.Kind.UNAVAILABLE,
            "live" to PlatformException.Kind.LIVE,
            "rate_limited" to PlatformException.Kind.RATE_LIMITED,
            "network" to PlatformException.Kind.NETWORK,
            "unknown" to PlatformException.Kind.UNKNOWN,
            "something_new" to PlatformException.Kind.UNKNOWN,
        )

        expected.forEach { (name, kind) ->
            val failure = assertThrows(PlatformException::class.java) {
                PlatformMedia.parse("""{"error": {"kind": "$name", "detail": "d"}}""")
            }
            assertEquals("kind for $name", kind, failure.kind)
        }
    }

    @Test
    fun `an error without a kind is unknown`() {
        val failure = assertThrows(PlatformException::class.java) {
            PlatformMedia.parse("""{"error": {"detail": "d"}}""")
        }

        assertEquals(PlatformException.Kind.UNKNOWN, failure.kind)
    }

    @Test
    fun `output that is not what the engine promises is an engine problem`() {
        listOf("not json at all", "", "{}", """{"media": null}""", "[]").forEach { output ->
            val failure = assertThrows("for '$output'", PlatformException::class.java) { PlatformMedia.parse(output) }
            assertEquals("kind for '$output'", PlatformException.Kind.ENGINE, failure.kind)
        }
    }

    @Test
    fun `every kind has a message a person can read`() {
        PlatformException.Kind.entries.forEach { kind ->
            assertTrue("message for $kind", kind.message.length > 10)
            assertFalse("message for $kind mentions internals", kind.message.contains("yt-dlp", ignoreCase = true))
        }
    }

    private companion object {
        val FULL = """
            {"media": {
              "id": "dQw4w9WgXcQ",
              "title": "Never Gonna Give You Up",
              "uploader": "Rick Astley",
              "channel": "Rick Astley Official",
              "duration": 213,
              "webpage_url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
              "extractor_key": "Youtube",
              "is_live": false,
              "live_status": "not_live",
              "thumbnail": "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg",
              "formats": [
                {"format_id": "18", "url": "https://rr1.googlevideo.com/videoplayback?id=18", "ext": "mp4",
                 "protocol": "https", "width": 640, "height": 360, "fps": 25,
                 "vcodec": "avc1.42001E", "acodec": "mp4a.40.2", "tbr": 392.5, "abr": 96,
                 "filesize": null, "filesize_approx": 10485760, "format_note": "360p", "language": null,
                 "language_preference": null, "dynamic_range": "SDR",
                 "http_headers": {"User-Agent": "Mozilla/5.0", "Accept-Language": "en-us,en;q=0.5"}},
                {"format_id": "140", "url": "https://rr1.googlevideo.com/videoplayback?id=140", "ext": "m4a",
                 "protocol": "https", "width": null, "height": null, "fps": null,
                 "vcodec": "none", "acodec": "mp4a.40.2", "tbr": 129.5, "abr": 129.5,
                 "filesize": 3452816, "filesize_approx": null, "format_note": "medium", "language": "en",
                 "language_preference": 5, "dynamic_range": null,
                 "http_headers": {}}
              ]
            }}
        """.trimIndent()
    }

    @Test
    fun `a post's pictures and videos are read in order, with their headers`() {
        val media = PlatformMedia.parse(
            """{"media": {"id": "Cabc", "title": "Sunset", "uploader": "someone", "formats": [], "items": [
              {"url": "https://cdn.example/one.jpg", "kind": "image", "ext": "jpg", "width": 1080, "height": 1350,
               "http_headers": {}},
              {"url": "https://cdn.example/two.mp4", "kind": "video", "ext": "mp4", "width": null, "height": null,
               "http_headers": {"Referer": "https://www.instagram.com/"}},
              {"kind": "image", "ext": "jpg"},
              {"url": "https://cdn.example/three.mp3", "kind": "audio", "ext": "mp3"}
            ]}}"""
        )

        assertEquals(listOf("one.jpg", "two.mp4", "three.mp3"), media.items.map { it.url.substringAfterLast('/') })
        assertEquals(ItemKind.SOUND, media.items[2].kind)
        assertEquals(ItemKind.PICTURE, media.items[0].kind)
        assertEquals(ItemKind.VIDEO, media.items[1].kind)
        assertEquals(1350, media.items[0].height)
        assertNull(media.items[1].width)
        assertEquals(mapOf("Referer" to "https://www.instagram.com/"), media.items[1].headers)
        assertEquals("image/jpeg", media.items[0].mimeType)
        assertEquals("video/mp4", media.items[1].mimeType)
        assertTrue(media.formats.isEmpty())
    }

    @Test
    fun `a video has no items`() {
        assertTrue(PlatformMedia.parse(FULL).items.isEmpty())
    }

    @Test
    fun `the video's language and the site's subtitles are read`() {
        val media = PlatformMedia.parse(
            """{"media": {"title": "Talk", "formats": [], "language": "en", "subtitles": [
              {"language": "en", "url": "https://www.youtube.com/api/timedtext?lang=en&fmt=vtt", "automatic": false},
              {"language": "en-orig", "url": "https://www.youtube.com/api/timedtext?lang=en&kind=asr", "automatic": true},
              {"language": "de"},
              {"url": "https://subs.example/x.vtt"}
            ]}}"""
        )

        assertEquals("en", media.language)
        assertEquals(listOf("en" to false, "en-orig" to true), media.subtitles.map { it.language to it.automatic })
        assertEquals("https://www.youtube.com/api/timedtext?lang=en&fmt=vtt", media.subtitles[0].url)
    }

    @Test
    fun `subtitle tracks with non-HTTP schemes or relative URLs are dropped`() {
        val media = PlatformMedia.parse(
            """{"media": {"title": "Talk", "formats": [], "subtitles": [
              {"language": "en", "url": "https://subs.example/en.vtt", "automatic": false},
              {"language": "fr", "url": "http://subs.example/fr.vtt", "automatic": false},
              {"language": "de", "url": "file:///etc/passwd", "automatic": false},
              {"language": "es", "url": "ftp://subs.example/es.vtt", "automatic": false},
              {"language": "ja", "url": "javascript:alert(1)", "automatic": false},
              {"language": "it", "url": "/relative/it.vtt", "automatic": false},
              {"language": "pt", "url": "subs/pt.vtt", "automatic": false}
            ]}}"""
        )

        assertEquals(
            listOf("en" to "https://subs.example/en.vtt", "fr" to "http://subs.example/fr.vtt"),
            media.subtitles.map { it.language to it.url },
        )
    }

    @Test
    fun `a video's chapters are read and put right`() {
        val media = PlatformMedia.parse(
            """{"media": {"title": "Talk", "formats": [], "duration": 120, "chapters": [
              {"start": 30.5, "end": 200, "title": "The  answer"},
              {"start": 0, "end": 30.5, "title": "Intro"},
              {"start": "soon", "end": 5}
            ]}}"""
        )

        assertEquals(
            listOf(Chapter(0, 30_500, "Intro"), Chapter(30_500, 120_000, "The answer")),
            media.chapters,
        )
        assertTrue(PlatformMedia.parse(FULL).chapters.isEmpty())
    }

    @Test
    fun `a video whose site lists no subtitles has none`() {
        val media = PlatformMedia.parse(FULL)
        assertNull(media.language)
        assertTrue(media.subtitles.isEmpty())
    }

    @Test
    fun `a DASH format's fragments are read in order and default to empty`() {
        val media = PlatformMedia.parse(
            """{"media": {"title": "T", "formats": [
              {"format_id": "v720", "url": "https://cdn.example/manifest.mpd", "protocol": "http_dash_segments",
               "fragments": ["https://cdn.example/init.mp4", "https://cdn.example/1.m4s"]},
              {"format_id": "18", "url": "https://cdn.example/18"}
            ]}}""",
        )

        assertEquals(listOf("https://cdn.example/init.mp4", "https://cdn.example/1.m4s"), media.formats[0].fragments)
        assertTrue(media.formats[0].isSavableStream)
        assertTrue(media.formats[1].fragments.isEmpty())
    }

    @Test
    fun `format preference is parsed and unplayable tracks are detected`() {
        val media = PlatformMedia.parse(
            """{"media": {"title": "T", "formats": [
              {"format_id": "b2", "url": "https://cdn.example/b2.mp4", "vcodec": "bytevc2",
               "format_note": "UNPLAYABLE", "preference": -100},
              {"format_id": "b2-sub", "url": "https://cdn.example/b2s.mp4", "vcodec": "ByteVC2.0.1",
               "preference": -100},
              {"format_id": "note-only", "url": "https://cdn.example/no.mp4", "vcodec": "avc1.64001f",
               "format_note": "720p, unplayable", "preference": 0},
              {"format_id": "b1", "url": "https://cdn.example/b1.mp4", "vcodec": "bytevc1",
               "format_note": "720p", "preference": -2},
              {"format_id": "unset", "url": "https://cdn.example/u.mp4", "vcodec": "avc1.64001f",
               "preference": null}
            ]}}""",
        )

        assertEquals(-100, media.formats[0].preference)
        assertTrue(media.formats[0].isUnplayable)
        assertEquals(-100, media.formats[1].preference)
        assertTrue(media.formats[1].isUnplayable)
        assertEquals(0, media.formats[2].preference)
        assertTrue(media.formats[2].isUnplayable)
        assertEquals(-2, media.formats[3].preference)
        assertFalse("bytevc1 is playable", media.formats[3].isUnplayable)
        assertNull(media.formats[4].preference)
        assertFalse(media.formats[4].isUnplayable)
    }

    @Test
    fun `shared media parity fixture matches`() {
        val fixture = SharedFixtures.load("media-parity.json")
        val cases = fixture.objList("cases")
        assertTrue(cases.isNotEmpty())

        for (case in cases) {
            val name = case.str("name")
            val media = PlatformMedia.parse(case.obj("input").toJsonString())
            val exp = case.obj("expected")

            assertEquals("$name: title", exp.str("title"), media.title)
            assertEquals("$name: is_live", exp.bool("is_live"), media.isLive)
            if (exp.contains("id")) {
                assertEquals("$name: id", exp.optStr("id"), media.id)
            }
            if (exp.contains("author")) {
                assertEquals("$name: author", exp.optStr("author"), media.author)
            }
            if (exp.contains("duration_seconds")) {
                assertEquals("$name: duration_seconds", exp.optDouble("duration_seconds"), media.durationSeconds)
            }
            if (exp.contains("thumbnail_url")) {
                assertEquals("$name: thumbnail_url", exp.optStr("thumbnail_url"), media.thumbnailUrl)
            }

            val expFormats = exp.objList("formats")
            assertEquals("$name: formats len", expFormats.size, media.formats.size)
            for (i in expFormats.indices) {
                val actual = media.formats[i]
                val ef = expFormats[i]
                assertEquals("$name[$i]: id", ef.str("id"), actual.id)
                assertEquals("$name[$i]: format_id", ef.optStr("format_id"), actual.formatId)
                assertEquals("$name[$i]: url", ef.str("url"), actual.url)
                if (ef.contains("ext")) {
                    assertEquals("$name[$i]: ext", ef.optStr("ext"), actual.ext)
                }
                if (ef.contains("size_bytes")) {
                    assertEquals("$name[$i]: size_bytes", ef.optLong("size_bytes"), actual.sizeBytes)
                }
                if (ef.contains("exact_size")) {
                    assertEquals("$name[$i]: exact_size", ef.optLong("exact_size"), actual.exactSize)
                }
                if (ef.contains("dynamic_range")) {
                    assertEquals("$name[$i]: dynamic_range", ef.optStr("dynamic_range"), actual.dynamicRange)
                }
                if (ef.contains("width")) {
                    assertEquals("$name[$i]: width", ef.optInt("width"), actual.width)
                }
                if (ef.contains("height")) {
                    assertEquals("$name[$i]: height", ef.optInt("height"), actual.height)
                }
                if (ef.contains("fps")) {
                    assertEquals("$name[$i]: fps", ef.optDouble("fps"), actual.fps)
                }
                if (ef.contains("bitrate_kbps")) {
                    assertEquals("$name[$i]: bitrate_kbps", ef.optDouble("bitrate_kbps"), actual.bitrateKbps)
                }
                if (ef.contains("audio_bitrate_kbps")) {
                    assertEquals("$name[$i]: audio_bitrate_kbps", ef.optDouble("audio_bitrate_kbps"), actual.audioBitrateKbps)
                }
                assertEquals("$name[$i]: fragments", ef.strList("fragments"), actual.fragments)
                assertEquals("$name[$i]: is_savable_stream", ef.bool("is_savable_stream"), actual.isSavableStream)
                assertEquals("$name[$i]: is_loudness_compressed", ef.bool("is_loudness_compressed"), actual.isLoudnessCompressed)
                assertEquals("$name[$i]: is_standard_range", ef.bool("is_standard_range"), actual.isStandardRange)
                val expHeaders = ef.objList("headers").associate { it.str("name") to it.str("value") }
                assertEquals("$name[$i]: headers", expHeaders, actual.headers)
            }

            val expItems = exp.objList("items")
            assertEquals("$name: items len", expItems.size, media.items.size)
            for (i in expItems.indices) {
                val actual = media.items[i]
                val ei = expItems[i]
                assertEquals("$name item[$i]: url", ei.str("url"), actual.url)
                assertEquals("$name item[$i]: kind", ei.str("kind"), actual.kind.noun)
                assertEquals("$name item[$i]: ext", ei.str("ext"), actual.ext)
                val expHeaders = ei.objList("headers").associate { it.str("name") to it.str("value") }
                assertEquals("$name item[$i]: headers", expHeaders, actual.headers)
            }

            val expSubs = exp.objList("subtitles")
            assertEquals("$name: subtitles len", expSubs.size, media.subtitles.size)
            for (i in expSubs.indices) {
                val actual = media.subtitles[i]
                val es = expSubs[i]
                assertEquals("$name sub[$i]: language", es.str("language"), actual.language)
                assertEquals("$name sub[$i]: url", es.str("url"), actual.url)
                assertEquals("$name sub[$i]: automatic", es.bool("automatic"), actual.automatic)
            }
        }
    }
}
