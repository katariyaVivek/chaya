package com.chaya.app.platform

import com.chaya.app.SharedFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Shared media-link cases from `desktop/core/tests/fixtures/links.json`, plus Android `ProfileMatcher` routing. */
class PlatformMatcherTest {

    private val fixture = SharedFixtures.load("links.json")
    private val parityFixture = SharedFixtures.load("links-parity.json")

    private fun platformOf(name: String): Platform = when (name) {
        "youtube" -> Platform.YOUTUBE
        "tiktok" -> Platform.TIKTOK
        "instagram" -> Platform.INSTAGRAM
        "x" -> Platform.TWITTER
        "pinterest" -> Platform.PINTEREST
        else -> error("Unknown platform '$name'")
    }

    @Test
    fun `shared media fixture cases match`() {
        for (case in fixture.objList("media")) {
            val url = case.str("url")
            val match = PlatformMatcher.match(url)
            assertEquals("platform of $url", platformOf(case.str("platform")), match?.platform)
            assertEquals("id of $url", case.str("id"), match?.id)
            assertEquals("url of $url", case.optStr("expected_url") ?: url.trim(), match?.url)
            case.optStr("looking_for")?.let { expected ->
                assertEquals("lookingFor of $url", expected, match?.lookingFor)
            }
            assertEquals("matchAny of $url", match, PlatformMatcher.matchAny(url))
        }
    }

    @Test
    fun `shared not_media fixture cases return null`() {
        for (url in fixture.strList("not_media")) {
            assertNull("match() should be null for $url", PlatformMatcher.match(url))
        }
    }

    @Test
    fun `shared match_any_other and not_match_any fixture cases match`() {
        for (case in fixture.objList("match_any_other")) {
            val url = case.str("url")
            val expectedHost = case.str("host")
            val match = PlatformMatcher.matchAny(url)
            assertEquals("platform of $url", Platform.OTHER, match?.platform)
            assertEquals("host of $url", expectedHost, match?.host)
            assertEquals("siteName of $url", expectedHost, match?.siteName)
            assertEquals("url of $url", url, match?.url)
            assertNull("match() should stay null for $url", PlatformMatcher.match(url))
        }
        for (url in fixture.strList("not_match_any")) {
            assertNull("matchAny() should be null for $url", PlatformMatcher.matchAny(url))
        }
    }

    @Test
    fun `mobile x and Instagram profile pages stay out of media matching and route to ProfileMatcher`() {
        for (url in listOf(
            "https://mobile.x.com/home",
            "https://mobile.x.com/someone",
            "https://www.instagram.com/someone/",
            "https://www.instagram.com/someone/reels/",
            "https://www.instagram.com/someone/posts/",
        )) {
            assertNull("match() should be null for $url", PlatformMatcher.match(url))
            assertNull("matchAny() should be null for $url", PlatformMatcher.matchAny(url))
        }
        assertEquals(Platform.TWITTER, ProfileMatcher.match("https://mobile.x.com/someone")?.platform)
        assertEquals("someone", ProfileMatcher.match("https://mobile.x.com/someone")?.username)
        assertEquals(Platform.INSTAGRAM, ProfileMatcher.match("https://www.instagram.com/someone/")?.platform)
        assertEquals("someone", ProfileMatcher.match("https://www.instagram.com/someone/reels/")?.username)
    }

    @Test
    fun `shared parity fixture media and matchAny cases match`() {
        for (case in parityFixture.objList("media")) {
            val url = case.str("url")
            val match = PlatformMatcher.match(url)
            assertEquals("platform of $url", platformOf(case.str("platform")), match?.platform)
            assertEquals("id of $url", case.str("id"), match?.id)
            assertEquals("url of $url", case.optStr("expected_url") ?: url, match?.url)
            case.optStr("looking_for")?.let { expected ->
                assertEquals("lookingFor of $url", expected, match?.lookingFor)
            }
            assertEquals("matchAny of $url", match, PlatformMatcher.matchAny(url))
        }

        for (url in parityFixture.strList("not_media")) {
            assertNull("match() should be null for $url", PlatformMatcher.match(url))
        }

        for (case in parityFixture.objList("match_any_other")) {
            val url = case.str("url")
            val expectedHost = case.str("host")
            val expectedUrl = case.optStr("expected_url") ?: url
            val match = PlatformMatcher.matchAny(url)
            assertEquals("platform of $url", Platform.OTHER, match?.platform)
            assertEquals("host of $url", expectedHost, match?.host)
            assertEquals("siteName of $url", expectedHost, match?.siteName)
            assertEquals("url of $url", expectedUrl, match?.url)
            assertNull("match() should stay null for $url", PlatformMatcher.match(url))
        }

        for (url in parityFixture.strList("not_match_any")) {
            assertNull("matchAny() should be null for $url", PlatformMatcher.matchAny(url))
        }
    }

    @Test
    fun `shared parity fixture playlist and channel cases match without changing single-video matching`() {
        fun kindOf(name: String): PlaylistKind = when (name) {
            "playlist" -> PlaylistKind.PLAYLIST
            "channel" -> PlaylistKind.CHANNEL
            "watch_playlist" -> PlaylistKind.WATCH_PLAYLIST
            else -> error("Unknown playlist kind '$name'")
        }

        for (case in parityFixture.objList("playlists")) {
            val url = case.str("url")
            val expectedKind = kindOf(case.str("kind"))
            val expectedUrl = case.optStr("expected_url") ?: url
            val expectedVideoId = case.optStr("video_id")
            val match = PlatformMatcher.matchPlaylist(url)
            assertEquals("platform of $url", platformOf(case.str("platform")), match?.platform)
            assertEquals("kind of $url", expectedKind, match?.kind)
            assertEquals("id of $url", case.str("id"), match?.id)
            assertEquals("videoId of $url", expectedVideoId, match?.videoId)
            assertEquals("url of $url", expectedUrl, match?.url)

            when (expectedKind) {
                PlaylistKind.PLAYLIST, PlaylistKind.CHANNEL -> {
                    assertNull("match() must still return null for $url", PlatformMatcher.match(url))
                    assertNull("matchAny() must still return null for $url", PlatformMatcher.matchAny(url))
                }
                PlaylistKind.WATCH_PLAYLIST -> {
                    val single = PlatformMatcher.match(url)
                    assertEquals("match() must still return single video for $url", expectedVideoId, single?.id)
                    assertEquals("matchAny() must still return single video for $url", single, PlatformMatcher.matchAny(url))
                }
            }
        }

        for (url in parityFixture.strList("not_playlists")) {
            assertNull("matchPlaylist() should be null for $url", PlatformMatcher.matchPlaylist(url))
        }
    }
}
