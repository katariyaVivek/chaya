package com.chaya.app.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Same table as sancika's matcher test, plus the extra link shapes chaya also accepts. */
class PlatformMatcherTest {

    private fun assertMatches(url: String, platform: Platform, id: String) {
        val match = PlatformMatcher.match(url)
        assertEquals("platform of $url", platform, match?.platform)
        assertEquals("id of $url", id, match?.id)
    }

    @Test
    fun `links from sancika's test table match`() {
        assertMatches("https://www.youtube.com/watch?v=dQw4w9WgXcQ", Platform.YOUTUBE, "dQw4w9WgXcQ")
        assertMatches("https://youtu.be/dQw4w9WgXcQ", Platform.YOUTUBE, "dQw4w9WgXcQ")
        assertMatches("https://youtube.com/shorts/abc123", Platform.YOUTUBE, "abc123")
        assertMatches("https://music.youtube.com/watch?v=music123", Platform.YOUTUBE, "music123")
        assertMatches("https://www.tiktok.com/@creator/video/7390123456789012345", Platform.TIKTOK, "7390123456789012345")
        assertMatches("https://vm.tiktok.com/ZMabc123/", Platform.TIKTOK, "ZMabc123")
        assertMatches("https://www.tiktok.com/t/ZPabc123/", Platform.TIKTOK, "ZPabc123")
        assertMatches("https://www.instagram.com/p/Cabc123/", Platform.INSTAGRAM, "p/Cabc123")
        assertMatches("https://www.instagram.com/reel/Cdef456/", Platform.INSTAGRAM, "reel/Cdef456")
        assertMatches("https://www.instagram.com/stories/account/123456789/", Platform.INSTAGRAM, "stories/account/123456789")
        assertMatches("https://twitter.com/user/status/1234567890", Platform.TWITTER, "1234567890")
        assertMatches("https://x.com/user/status/1234567890", Platform.TWITTER, "1234567890")
        assertMatches("https://t.co/abc123", Platform.TWITTER, "abc123")
    }

    @Test
    fun `other link shapes people actually share also match`() {
        assertMatches("https://m.youtube.com/watch?v=abc123&t=42s", Platform.YOUTUBE, "abc123")
        assertMatches("https://www.youtube.com/live/liveid99", Platform.YOUTUBE, "liveid99")
        assertMatches("https://www.youtube.com/embed/embedid1", Platform.YOUTUBE, "embedid1")
        assertMatches("https://www.youtube.com/watch?feature=share&v=late123", Platform.YOUTUBE, "late123")
        assertMatches("https://www.instagram.com/reels/Creel789/", Platform.INSTAGRAM, "reels/Creel789")
        assertMatches("https://mobile.twitter.com/user/status/987654321?s=20", Platform.TWITTER, "987654321")
        assertMatches("https://vt.tiktok.com/ZSabc/", Platform.TIKTOK, "ZSabc")
    }

    @Test
    fun `pins match on every Pinterest site and as short links`() {
        assertMatches("https://www.pinterest.com/pin/664281013778109217/", Platform.PINTEREST, "664281013778109217")
        assertMatches("https://pinterest.com/pin/1084663891475263837", Platform.PINTEREST, "1084663891475263837")
        assertMatches("https://www.pinterest.co.uk/pin/123/sent/?invite_code=abc", Platform.PINTEREST, "123")
        assertMatches("https://de.pinterest.com/pin/456/", Platform.PINTEREST, "456")
        assertMatches("https://www.pinterest.com.au/pin/789/", Platform.PINTEREST, "789")
        assertMatches("https://pinterest.com/pin/blue-lagoon-nails-video--2885187256207927", Platform.PINTEREST, "2885187256207927")
        assertMatches("https://pin.it/4aBcDeF", Platform.PINTEREST, "4aBcDeF")
    }

    @Test
    fun `hosts are matched ignoring case and surrounding spaces`() {
        assertMatches("  HTTPS://WWW.YOUTUBE.COM/watch?v=Case1  ", Platform.YOUTUBE, "Case1")
    }

    @Test
    fun `the original link is kept untouched apart from trimming`() {
        val match = PlatformMatcher.match("  https://youtu.be/abc123?si=xyz  ")

        assertEquals("https://youtu.be/abc123?si=xyz", match?.url)
    }

    @Test
    fun `pages that are not a single video do not match`() {
        assertNull(PlatformMatcher.match("https://www.youtube.com/"))
        assertNull(PlatformMatcher.match("https://www.youtube.com/@creator"))
        assertNull(PlatformMatcher.match("https://www.youtube.com/results?search_query=cats"))
        assertNull(PlatformMatcher.match("https://www.instagram.com/someone/"))
        assertNull(PlatformMatcher.match("https://www.tiktok.com/@creator"))
        assertNull(PlatformMatcher.match("https://x.com/home"))
        assertNull(PlatformMatcher.match("https://www.pinterest.com/"))
        assertNull(PlatformMatcher.match("https://www.pinterest.com/someone/recipes/"))
        assertNull(PlatformMatcher.match("https://www.pinterest.com/search/pins/?q=cats"))
    }

    @Test
    fun `unsupported and malformed links return null`() {
        assertNull(PlatformMatcher.match("https://example.com/watch?v=123"))
        assertNull(PlatformMatcher.match("not-a-url"))
        assertNull(PlatformMatcher.match(""))
        assertNull(PlatformMatcher.match("ftp://youtube.com/watch?v=abc"))
        assertNull(PlatformMatcher.match("https://notyoutube.com/watch?v=abc"))
        assertNull(PlatformMatcher.match("https://youtube.com.evil.example/watch?v=abc"))
        assertNull(PlatformMatcher.match("https://notpinterest.com/pin/123/"))
        assertNull(PlatformMatcher.match("https://pinterest.com.evil.example/pin/123/"))
    }

    @Test
    fun `a post may hold only pictures, so its lookup is for the post`() {
        assertEquals("post", PlatformMatcher.match("https://www.instagram.com/p/DAbc123/")!!.lookingFor)
        assertEquals("post", PlatformMatcher.match("https://x.com/someone/status/123")!!.lookingFor)
        assertEquals("video", PlatformMatcher.match("https://www.instagram.com/reel/DAbc123/")!!.lookingFor)
        assertEquals("video", PlatformMatcher.match("https://www.youtube.com/watch?v=dQw4w9WgXcQ")!!.lookingFor)
        assertEquals("pin", PlatformMatcher.match("https://www.pinterest.com/pin/123/")!!.lookingFor)
    }

    @Test
    fun `matchAny recognizes other yt-dlp sites with normalized hostnames`() {
        val cases = listOf(
            "https://vimeo.com/123456789" to "vimeo.com",
            "https://www.twitch.tv/videos/123456789" to "twitch.tv",
            "https://www.reddit.com/r/videos/comments/abc/title/" to "reddit.com",
            "https://soundcloud.com/artist/track" to "soundcloud.com",
            "https://www.bilibili.com/video/BV1xx411c7mD" to "bilibili.com",
        )
        for ((url, expectedHost) in cases) {
            val match = PlatformMatcher.matchAny(url)
            assertEquals("platform of $url", Platform.OTHER, match?.platform)
            assertEquals("host of $url", expectedHost, match?.host)
            assertEquals("siteName of $url", expectedHost, match?.siteName)
            assertEquals("url of $url", url, match?.url)
            // Passive five-site matcher stays null for non-five-site URLs.
            assertNull("match() should stay null for $url", PlatformMatcher.match(url))
        }
        // Known-site non-media pages still return null.
        assertNull(PlatformMatcher.matchAny("https://www.youtube.com/@creator"))
        assertNull(PlatformMatcher.matchAny("https://x.com/home"))
        assertNull(PlatformMatcher.matchAny("https://mobile.x.com/home"))
        assertNull(PlatformMatcher.matchAny("https://mobile.x.com/someone"))
        assertNull(PlatformMatcher.matchAny("https://www.instagram.com/someone/"))
        assertNull(PlatformMatcher.matchAny("https://www.instagram.com/someone/reels/"))
        assertNull(PlatformMatcher.matchAny("not-a-url"))
        assertNull(PlatformMatcher.matchAny("ftp://vimeo.com/123"))
    }

    @Test
    fun `mobile x status links and username-prefixed Instagram media links match`() {
        val mobileX = "https://mobile.x.com/user/status/987654321?s=20"
        assertMatches(mobileX, Platform.TWITTER, "987654321")
        assertEquals(PlatformMatcher.match(mobileX), PlatformMatcher.matchAny(mobileX))
        assertEquals("post", PlatformMatcher.match(mobileX)!!.lookingFor)

        val igPost = "https://www.instagram.com/some.one_1/p/Cabc123/"
        val igReel = "https://www.instagram.com/some.one_1/reel/Cdef456/"
        val igReels = "https://m.instagram.com/some.one_1/reels/Creel789/"
        val igTv = "https://instagram.com/some.one_1/tv/Ctv012/"
        assertMatches(igPost, Platform.INSTAGRAM, "p/Cabc123")
        assertMatches(igReel, Platform.INSTAGRAM, "reel/Cdef456")
        assertMatches(igReels, Platform.INSTAGRAM, "reels/Creel789")
        assertMatches(igTv, Platform.INSTAGRAM, "tv/Ctv012")
        assertEquals(PlatformMatcher.match(igPost), PlatformMatcher.matchAny(igPost))
        assertEquals(PlatformMatcher.match(igReel), PlatformMatcher.matchAny(igReel))
        assertEquals("post", PlatformMatcher.match(igPost)!!.lookingFor)
        assertEquals("video", PlatformMatcher.match(igReel)!!.lookingFor)
        assertEquals("video", PlatformMatcher.match(igReels)!!.lookingFor)
        assertEquals("video", PlatformMatcher.match(igTv)!!.lookingFor)
        // Stories paths still keep their three-segment id even when the account name is a media keyword.
        assertMatches("https://www.instagram.com/stories/p/123456789/", Platform.INSTAGRAM, "stories/p/123456789")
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
}
