package com.chaya.app.platform

import com.chaya.app.download.LookupSource
import com.chaya.app.download.TrackIdentity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * What a download remembers about the format it was looked up as, and how a fresh lookup finds the same one: by the
 * site's own id when there was one, with an invented id or an estimated size never counting as an identity.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LinkRelookupTest {

    private val page = "https://www.youtube.com/watch?v=jNQXAC9IVRw"

    private val picture = PlatformFormatFixtures.format(
        id = "137", url = "https://rr1.googlevideo.com/videoplayback?id=1&lmt=1700000000", width = 1920, height = 1080,
        vcodec = "avc1.640028", acodec = "none", size = 4000, formatId = "137", exactSize = 4000,
    )
    private val sound = PlatformFormatFixtures.format(
        id = "140", ext = "m4a", url = "https://rr1.googlevideo.com/videoplayback?id=2&lmt=1700000001",
        vcodec = "none", acodec = "mp4a.40.2", size = 2000, formatId = "140", exactSize = 2000,
    )

    private fun media(vararg formats: PlatformFormat, items: List<PostItem> = emptyList()) = PlatformMedia(
        id = "x", title = "T", author = null, durationSeconds = null, thumbnailUrl = null, pageUrl = page,
        extractor = "Youtube", isLive = false, formats = formats.toList(), items = items,
    )

    private class Finder(val answer: (File?) -> PlatformMedia) : LinkFinder {
        val cookieFiles = mutableListOf<File?>()
        var existedWhileUsed = false

        override suspend fun find(url: String, cookieFile: File?): PlatformMedia {
            cookieFiles += cookieFile
            existedWhileUsed = cookieFile?.exists() == true
            return answer(cookieFile)
        }
    }

    private class Account : SignIn {
        val created = mutableListOf<File>()
        override fun isSignedIn(platform: Platform) = true
        override fun cookieFile(platform: Platform): File? = File.createTempFile("signin", ".txt").also { created += it }
    }

    // ---- what is kept ---- //

    @Test
    fun `an id the engine made up and an estimated size are not identities`() {
        val parsed = PlatformMedia.parse(
            """{"media": {"title": "T", "formats": [
                {"format_id": null, "url": "https://cdn.example/a.mp4", "filesize_approx": 5000},
                {"format_id": "18", "url": "https://cdn.example/b.mp4", "filesize": 3000, "filesize_approx": 3100}
            ]}}""",
        ).formats

        assertNull("the address-derived id is no identity", parsed[0].formatId)
        assertNull("an estimate is no identity", parsed[0].exactSize)
        assertEquals(5000L, parsed[0].sizeBytes)
        assertEquals("18", parsed[1].formatId)
        assertEquals(3000L, parsed[1].exactSize)
        assertEquals(TrackIdentity("18", 3000L, null), parsed[1].identity())
        assertEquals(TrackIdentity(), parsed[0].identity())
    }

    @Test
    fun `the version is the lmt of a googlevideo address and nothing else's`() {
        assertEquals("1700000000", TrackIdentity.versionOf("https://rr1---sn-x.googlevideo.com/videoplayback?a=b&lmt=1700000000&c=d"))
        assertEquals("1700000000", TrackIdentity.versionOf("https://googlevideo.com/videoplayback?lmt=1700000000"))
        assertNull(TrackIdentity.versionOf("https://cdn.example/videoplayback?lmt=1700000000"))
        assertNull(TrackIdentity.versionOf("https://rr1.googlevideo.com/videoplayback?id=1"))
        assertNull(TrackIdentity.versionOf("https://evilgooglevideo.com/videoplayback?lmt=1"))
        assertNull(TrackIdentity.versionOf("not an address"))
    }

    @Test
    fun `a joined choice keeps the link it was looked up from and each track's identity`() {
        val choice = PlatformChoice("1080p", "", 1080, picture, sound, isAudioOnly = false)

        val request = choice.toDownloadRequest(media(picture, sound), pageUrl = page, usedSignIn = true)

        assertEquals(
            LookupSource(
                url = page, usedSignIn = true, choice = "1080p",
                picture = TrackIdentity("137", 4000L, "1700000000"),
                sound = TrackIdentity("140", 2000L, "1700000001"),
            ),
            request.lookup,
        )
    }

    @Test
    fun `a post's item keeps which item it was`() {
        val item = PostItem("https://cdn.example/two.jpg", isVideo = false, ext = "jpg", width = 1, height = 1)

        val request = item.toDownloadRequest(media(), number = 2, count = 3, pageUrl = "https://www.instagram.com/p/abc/")

        assertEquals("https://www.instagram.com/p/abc/", request.lookup?.url)
        assertEquals(LinkRelookup.itemChoice(1), request.lookup?.choice)
        assertFalse(request.lookup!!.usedSignIn)
    }

    // ---- finding it again ---- //

    private fun relookup(finder: Finder, signIn: SignIn = SignIn.None) = LinkRelookup(finder, signIn, canJoin = { true })

    @Test
    fun `the same format is found by its id, with its fresh address and headers`() = runBlocking {
        val freshPicture = picture.copy(url = "https://rr2.googlevideo.com/videoplayback?id=1&lmt=1700000000&expire=2", headers = mapOf("A" to "b"))
        val freshSound = sound.copy(url = "https://rr2.googlevideo.com/videoplayback?id=2&lmt=1700000001&expire=2")
        // Another format first: nothing is picked by position or by quality when ids are there.
        val other = picture.copy(id = "299", formatId = "299", url = "https://rr2.googlevideo.com/other")
        val finder = Finder { media(other, freshSound, freshPicture) }
        val source = LookupSource(page, picture = picture.identity(), sound = sound.identity(), choice = "1080p")

        val found = relookup(finder).find(source, wantSound = true)!!

        assertEquals(freshPicture.url, found.picture.url)
        assertEquals(mapOf("A" to "b"), found.picture.headers)
        assertEquals(freshSound.url, found.sound?.url)
        assertTrue(source.picture.sameFileAs(found.picture.identity))
        assertTrue(source.sound!!.sameFileAs(found.sound!!.identity))
    }

    @Test
    fun `a format whose id is gone is not swapped for another`() = runBlocking {
        val finder = Finder { media(picture.copy(id = "299", formatId = "299"), sound) }
        val source = LookupSource(page, picture = picture.identity(), sound = sound.identity(), choice = "1080p")

        assertNull(relookup(finder).find(source, wantSound = true))
    }

    @Test
    fun `without ids the same choice is found by its label, and nothing then counts as the same file`() = runBlocking {
        val bare = picture.copy(formatId = null, exactSize = null, url = "https://cdn.example/v")
        val bareSound = sound.copy(formatId = null, exactSize = null, url = "https://cdn.example/a")
        val finder = Finder { media(bare, bareSound) }
        val source = LookupSource(page, choice = "1080p", picture = bare.identity(), sound = bareSound.identity())

        val found = relookup(finder).find(source, wantSound = true)!!

        assertEquals("https://cdn.example/v", found.picture.url)
        assertFalse("with no ids, saved bytes always restart", source.picture.sameFileAs(found.picture.identity))
    }

    @Test
    fun `a download migrated without ids is found again by its picture size, and its bytes restart`() = runBlocking {
        val bare = picture.copy(formatId = null, exactSize = null, url = "https://cdn.example/v")
        val bareSound = sound.copy(formatId = null, exactSize = null, url = "https://cdn.example/a")
        val finder = Finder { media(bare.copy(fps = 60.0), bareSound) } // now labelled "1080p60"
        // What the 7 to 8 migration leaves: the size it was saved at, no ids.
        val source = LookupSource(page, choice = "1080p", picture = TrackIdentity(), sound = TrackIdentity())

        val found = relookup(finder).find(source, wantSound = true)!!

        assertEquals("https://cdn.example/v", found.picture.url)
        assertFalse(source.picture.sameFileAs(found.picture.identity))
    }

    @Test
    fun `a post's item is found again by its number`() = runBlocking {
        val items = listOf(
            PostItem("https://cdn.example/one.jpg", false, "jpg", 1, 1),
            PostItem("https://cdn.example/two-fresh.jpg", false, "jpg", 1, 1, headers = mapOf("Referer" to "r")),
        )
        val finder = Finder { media(items = items).copy(formats = emptyList()) }
        val source = LookupSource("https://www.instagram.com/p/abc/", choice = LinkRelookup.itemChoice(1))

        val found = relookup(finder).find(source, wantSound = false)!!

        assertEquals("https://cdn.example/two-fresh.jpg", found.picture.url)
        assertEquals(mapOf("Referer" to "r"), found.picture.headers)
    }

    @Test
    fun `a lookup that fails finds nothing`() = runBlocking {
        val finder = Finder { throw PlatformException(PlatformException.Kind.NETWORK) }

        assertNull(relookup(finder).find(LookupSource(page, picture = picture.identity()), wantSound = false))
    }

    // ---- sign-in ---- //

    @Test
    fun `a refresh uses the sign-in only when the first lookup did`() = runBlocking {
        val account = Account()
        val finder = Finder { media(picture) }

        relookup(finder, account).find(LookupSource(page, usedSignIn = false, picture = picture.identity()), wantSound = false)
        assertNull("the person did not choose the sign-in", finder.cookieFiles.single())
        assertTrue(account.created.isEmpty())

        val found = relookup(finder, account).find(LookupSource(page, usedSignIn = true, picture = picture.identity()), wantSound = false)
        assertNotNull(found)
        assertNotNull(finder.cookieFiles.last())
        assertTrue(finder.existedWhileUsed)
        assertFalse("the cookies are deleted afterwards", account.created.single().exists())
    }

    @Test
    fun `a non-five-site download refreshes cleanly without cookies`() = runBlocking {
        val vimeoUrl = "https://vimeo.com/123456789"
        val freshPicture = picture.copy(url = "https://vod.vimeo.com/fresh-1080p.mp4", formatId = "1080")
        val finder = Finder { media(freshPicture).copy(pageUrl = vimeoUrl, extractor = "Vimeo") }
        val source = LookupSource(vimeoUrl, usedSignIn = false, choice = "1080p", picture = freshPicture.identity())

        val found = relookup(finder).find(source, wantSound = false)

        assertNotNull(found)
        assertEquals("https://vod.vimeo.com/fresh-1080p.mp4", found!!.picture.url)
        assertNull(finder.cookieFiles.single())
    }

    @Test
    fun `relookup with default predicate resolves 4K VP9 WebM and AV1 MP4 tracks`() = runBlocking {
        val vp9 = PlatformFormatFixtures.format(
            id = "313", ext = "webm", url = "https://rr2.googlevideo.com/videoplayback?id=313&lmt=1700000010",
            width = 3840, height = 2160, vcodec = "vp09.00.51.08", acodec = "none",
            formatId = "313", exactSize = 90_000,
        )
        val opus = PlatformFormatFixtures.format(
            id = "251", ext = "webm", url = "https://rr2.googlevideo.com/videoplayback?id=251&lmt=1700000011",
            vcodec = "none", acodec = "opus", formatId = "251", exactSize = 5_000,
        )
        val av1 = PlatformFormatFixtures.format(
            id = "401", ext = "mp4", url = "https://rr2.googlevideo.com/videoplayback?id=401&lmt=1700000012",
            width = 3840, height = 2160, vcodec = "av01.0.12M.08", acodec = "none",
            formatId = null, exactSize = null,
        )

        val webmFinder = Finder { media(vp9, opus) }
        val webmSource = LookupSource(page, choice = "2160p", picture = vp9.identity(), sound = opus.identity())
        val freshWebm = LinkRelookup(webmFinder).find(webmSource, wantSound = true)!!
        assertEquals(vp9.url, freshWebm.picture.url)
        assertEquals(opus.url, freshWebm.sound?.url)

        val av1Finder = Finder { media(av1, sound.copy(formatId = null, exactSize = null)) }
        val av1Source = LookupSource(page, choice = "2160p", picture = TrackIdentity(), sound = TrackIdentity())
        val freshAv1 = LinkRelookup(av1Finder).find(av1Source, wantSound = true)!!
        assertEquals(av1.url, freshAv1.picture.url)
        assertEquals(sound.url, freshAv1.sound?.url)
    }
}
