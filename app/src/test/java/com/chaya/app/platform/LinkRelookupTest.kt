package com.chaya.app.platform

import com.chaya.app.SharedFixtures
import com.chaya.app.download.LookupSource
import com.chaya.app.download.TrackIdentity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
        val item = PostItem("https://cdn.example/two.jpg", kind = ItemKind.PICTURE, ext = "jpg", width = 1, height = 1)

        val request = item.toDownloadRequest(media(), number = 2, count = 3, pageUrl = "https://www.instagram.com/p/abc/")

        assertEquals("https://www.instagram.com/p/abc/", request.lookup?.url)
        assertEquals(LinkRelookup.itemChoice(1), request.lookup?.choice)
        assertFalse(request.lookup!!.usedSignIn)
    }

    // ---- finding it again ---- //

    private fun relookup(finder: Finder, signIn: SignIn = SignIn.None) = LinkRelookup(finder, signIn, canJoin = { true })

    @Test
    fun `a file found in an ordinary page is found there again`() = runBlocking {
        val address = "https://a.example/story"
        val fresh = picture.copy(url = "https://cdn.example/moon.mp4?expires=2")
        val finder = object : LinkFinder {
            override suspend fun find(url: String, cookieFile: File?) = throw PlatformException(PlatformException.Kind.UNSUPPORTED)
            override suspend fun findOnPage(url: String, cookieFile: File?) = media(fresh).also { assertEquals(address, url) }
        }
        val found = LinkRelookup(finder, SignIn.None, canJoin = { true }).find(LookupSource(address, picture = fresh.identity()), wantSound = false)
        assertEquals(fresh.url, found?.picture?.url)
    }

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
            PostItem("https://cdn.example/one.jpg", ItemKind.PICTURE, "jpg", 1, 1),
            PostItem("https://cdn.example/two-fresh.jpg", ItemKind.PICTURE, "jpg", 1, 1, headers = mapOf("Referer" to "r")),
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

    @Test
    fun `ID-matched refresh rejects manifest formats and mismatched track kinds`() = runBlocking {
        val hlsVideo = picture.copy(
            id = "137", formatId = "137", protocol = "m3u8_native",
            url = "https://cdn.example/137/index.m3u8", audioCodec = "mp4a.40.2",
        )
        val hlsAudio = sound.copy(
            id = "140", formatId = "140", protocol = "m3u8_native",
            url = "https://cdn.example/140/index.m3u8",
        )
        val videoSource = LookupSource(page, choice = "1080p", picture = picture.identity(), sound = sound.identity())
        val singleVideoSource = LookupSource(page, choice = "1080p", picture = picture.identity())
        val audioSource = LookupSource(page, choice = "Audio only", picture = sound.identity())

        // Reject manifest on picture or sound.
        assertNull(relookup(Finder { media(hlsVideo) }).find(singleVideoSource, wantSound = false))
        assertNull(relookup(Finder { media(hlsVideo, sound) }).find(videoSource, wantSound = true))
        assertNull(relookup(Finder { media(picture, hlsAudio) }).find(videoSource, wantSound = true))
        assertNull(relookup(Finder { media(hlsAudio) }).find(audioSource, wantSound = false))

        // Reject mismatched isAudioOnly when wantSound is false.
        val audioWithVideoId = sound.copy(id = "137", formatId = "137")
        val videoWithAudioId = picture.copy(id = "140", formatId = "140", audioCodec = "mp4a.40.2")
        assertNull(relookup(Finder { media(audioWithVideoId) }).find(singleVideoSource, wantSound = false))
        assertNull(relookup(Finder { media(videoWithAudioId) }).find(audioSource, wantSound = false))

        // Reject mismatched isAudioOnly when wantSound is true.
        assertNull(relookup(Finder { media(audioWithVideoId, sound) }).find(videoSource, wantSound = true))
        assertNull(relookup(Finder { media(picture, videoWithAudioId) }).find(videoSource, wantSound = true))

        // Valid direct audio-only ID match still succeeds.
        val foundAudio = relookup(Finder { media(sound) }).find(audioSource, wantSound = false)
        assertNotNull(foundAudio)
        assertEquals(sound.url, foundAudio!!.picture.url)
    }

    @Test
    fun `a stream's refresh finds the same stream by id or label and never a plain file`() = runBlocking {
        val hls = PlatformFormatFixtures.format(
            id = "hls-720", formatId = "hls-720", ext = "mp4", protocol = "m3u8_native", width = 1280, height = 720,
            url = "https://cdn.example/fresh/720.m3u8", vcodec = "avc1.640028", acodec = "mp4a.40.2",
        )
        val unsized = PlatformFormatFixtures.format(
            id = "hls", ext = "ts", protocol = "m3u8_native",
            url = "https://cdn.example/fresh/master.m3u8", vcodec = "avc1.640028", acodec = "mp4a.40.2",
        )
        val audioHls = PlatformFormatFixtures.format(
            id = "hls-audio", formatId = "hls-audio", ext = "ts", protocol = "m3u8_native",
            url = "https://cdn.example/fresh/audio.m3u8", vcodec = "none", acodec = "mp4a.40.2",
        )
        val direct = PlatformFormatFixtures.format(
            id = "hls-720", formatId = "hls-720", ext = "mp4", width = 1280, height = 720,
            url = "https://cdn.example/fresh/720.mp4", vcodec = "avc1.640028", acodec = "mp4a.40.2",
        )
        val byId = LookupSource(page, choice = "720p", picture = TrackIdentity(formatId = "hls-720"))

        assertEquals(hls.url, relookup(Finder { media(hls) }).findStream(byId)?.picture?.url)
        assertEquals(hls.url, relookup(Finder { media(hls) }).findStream(LookupSource(page, choice = "720p"))?.picture?.url)
        assertEquals(unsized.url, relookup(Finder { media(unsized) }).findStream(LookupSource(page, choice = "Video"))?.picture?.url)
        assertEquals(
            audioHls.url,
            relookup(Finder { media(audioHls) }).findStream(LookupSource(page, choice = "Audio only", picture = audioHls.identity()))?.picture?.url,
        )

        assertNull(relookup(Finder { media(direct) }).findStream(byId))
        assertNull(relookup(Finder { media(direct) }).findStream(LookupSource(page, choice = "720p")))
        assertNull(relookup(Finder { media(audioHls.copy(id = "hls-720", formatId = "hls-720")) }).findStream(byId))
    }

    @Test
    fun `label-matched refresh rejects manifest formats and mismatched track kinds`() = runBlocking {
        val unsizedHls = PlatformFormatFixtures.format(
            id = "hls-unsized", ext = "ts", protocol = "m3u8_native",
            url = "https://cdn.example/master.m3u8", vcodec = "avc1.640028", acodec = "mp4a.40.2",
        )
        val sizedHls = PlatformFormatFixtures.format(
            id = "hls-720", ext = "mp4", protocol = "m3u8_native", width = 1280, height = 720,
            url = "https://cdn.example/720.m3u8", vcodec = "avc1.640028", acodec = "mp4a.40.2",
        )
        val audioHls = PlatformFormatFixtures.format(
            id = "hls-audio", ext = "ts", protocol = "m3u8_native",
            url = "https://cdn.example/audio.m3u8", vcodec = "none", acodec = "mp4a.40.2",
        )

        assertNull(relookup(Finder { media(unsizedHls) }).find(LookupSource(page, choice = "Video"), wantSound = false))
        assertNull(relookup(Finder { media(sizedHls) }).find(LookupSource(page, choice = "720p"), wantSound = false))
        assertNull(relookup(Finder { media(audioHls) }).find(LookupSource(page, choice = "Audio only"), wantSound = false))
        assertNull(relookup(Finder { media(sound.copy(formatId = null)) }).find(LookupSource(page, choice = "Audio only"), wantSound = true))

        // Valid direct audio-only label match still succeeds.
        val directAudio = sound.copy(formatId = null, exactSize = null)
        val foundAudio = relookup(Finder { media(directAudio) }).find(LookupSource(page, choice = "Audio only"), wantSound = false)
        assertNotNull(foundAudio)
        assertEquals(directAudio.url, foundAudio!!.picture.url)
    }

    @Test
    fun `auto 403 refresh and Try again never hand a refreshed manifest to the HTTP downloader`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val db = androidx.room.Room.inMemoryDatabaseBuilder(
            context,
            com.chaya.app.database.ChayaDatabase::class.java,
        ).allowMainThreadQueries().build()
        val requestedPaths = java.util.Collections.synchronizedList(mutableListOf<String>())
        val server = okhttp3.mockwebserver.MockWebServer()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                requestedPaths += request.path.orEmpty()
                return okhttp3.mockwebserver.MockResponse().setResponseCode(403)
            }
        }
        server.start()
        val manifestUrl = server.url("/refreshed.m3u8").toString()
        val manifestFormat = PlatformFormatFixtures.format(
            id = "18", formatId = "18", ext = "mp4", protocol = "m3u8_native",
            url = manifestUrl, width = 640, height = 360,
            vcodec = "avc1.42001E", acodec = "mp4a.40.2",
        )
        val lookupCount = java.util.concurrent.atomic.AtomicInteger(0)
        val finder = Finder {
            lookupCount.incrementAndGet()
            media(manifestFormat)
        }
        val manager = com.chaya.app.download.DownloadManager(
            context = context,
            dao = db.downloadDao(),
            downloader = com.chaya.app.download.HttpDownloader(chunkBytesFor = { null }),
            relookup = LinkRelookup(finder, canJoin = { true }),
        )
        try {
            manager.restore()
            val expiredUrl = server.url("/expired-18.mp4").toString()
            val lookup = LookupSource(
                url = page,
                choice = "360p",
                picture = TrackIdentity(formatId = "18"),
            )
            manager.startDownload(
                com.chaya.app.download.DownloadRequest(
                    url = expiredUrl,
                    pageUrl = page,
                    title = "Guarded Clip",
                    fileName = "Guarded Clip.mp4",
                    mimeType = "video/mp4",
                    lookup = lookup,
                ),
            )
            // First start hits 403 -> automatic relookup rejects the manifest -> task fails without requesting manifest URL.
            var waited = 0
            while (manager.downloads.value.firstOrNull()?.state != com.chaya.app.download.DownloadState.FAILED && waited < 200) {
                kotlinx.coroutines.delay(25)
                waited++
            }
            val failed = manager.downloads.value.single()
            assertEquals(com.chaya.app.download.DownloadState.FAILED, failed.state)
            assertEquals(1, lookupCount.get())
            assertEquals(listOf("/expired-18.mp4"), requestedPaths)

            // Try again after 403 -> eager relookup rejects the manifest -> falls back to original URL, never the manifest URL.
            manager.resumeDownload(failed.id)
            waited = 0
            while (lookupCount.get() < 2 && waited < 200) {
                kotlinx.coroutines.delay(25)
                waited++
            }
            while (manager.downloads.value.firstOrNull()?.state != com.chaya.app.download.DownloadState.FAILED && waited < 400) {
                kotlinx.coroutines.delay(25)
                waited++
            }
            assertEquals(com.chaya.app.download.DownloadState.FAILED, manager.downloads.value.single().state)
            assertTrue("expected Try again relookup to run: ${lookupCount.get()}", lookupCount.get() >= 2)
            assertTrue("manifest URL must never reach HttpDownloader: $requestedPaths", requestedPaths.none { it.endsWith(".m3u8") })
        } finally {
            manager.drainBackgroundWork()
            server.shutdown()
            db.close()
            File(context.filesDir, "downloads").deleteRecursively()
        }
    }

    @Test
    fun `parsed float and negative filesizes align sameFileAs identity`() {
        val cases = SharedFixtures.load("media-parity.json").obj("relookup")

        val initial = PlatformMedia.parse(cases.obj("float_exact_size_initial").toJsonString()).formats.single()
        val freshInt = PlatformMedia.parse(cases.obj("float_exact_size_fresh").toJsonString()).formats.single()
        assertEquals(1_048_576L, initial.exactSize)
        assertEquals(1_048_576L, freshInt.exactSize)
        assertTrue(
            "integer-valued float filesize must match integer filesize",
            initial.identity().sameFileAs(freshInt.identity()),
        )

        val fractional = PlatformMedia.parse(cases.obj("fractional_float_size").toJsonString()).formats.single()
        assertNull(fractional.exactSize)
        assertEquals(1_048_576L, fractional.sizeBytes)
        assertFalse(
            "fractional float filesize must not match exact identity",
            fractional.identity().sameFileAs(freshInt.identity()),
        )

        val negative = PlatformMedia.parse(cases.obj("negative_size_with_approx").toJsonString()).formats.single()
        assertNull(negative.exactSize)
        assertEquals(5_000L, negative.sizeBytes)
        assertFalse(
            "negative filesize has no exact identity",
            negative.identity().sameFileAs(negative.identity()),
        )
    }

    @Test
    fun `silent direct videos refresh on format-ID and label paths while rejecting stream swaps and missing-audio merges`() =
        runBlocking {
            val cases = SharedFixtures.load("media-parity.json").obj("format_selection")
            val ig = PlatformMedia.parse(cases.obj("silent_instagram_reel").toJsonString())
            val unsized = PlatformMedia.parse(cases.obj("silent_unsized_direct_video").toJsonString())

            // Sized silent direct video: format-ID path and label-fallback path (canJoin = false).
            val igChoice = FormatSelector.choices(ig, canMerge = false).first()
            assertEquals("1080p", igChoice.label)
            assertNull(igChoice.audioToMerge)
            val igFreshUrl = "https://scontent.cdninstagram.com/v/ig-1080-fresh.mp4"
            val igFresh = ig.copy(
                formats = ig.formats.map { if (it.id == "ig-1080") it.copy(url = igFreshUrl) else it },
            )
            val igRequest = igChoice.toDownloadRequest(ig, pageUrl = ig.pageUrl!!, usedSignIn = false)
            val igLookup = requireNotNull(igRequest.lookup)
            val igRelookup = LinkRelookup(Finder { igFresh }, canJoin = { false })

            val byId = igRelookup.find(igLookup, wantSound = false)!!
            assertEquals(igFreshUrl, byId.picture.url)
            assertNull(byId.sound)

            val igNoIds = igFresh.copy(formats = igFresh.formats.map { it.copy(formatId = null, exactSize = null) })
            val igLabelSource = igLookup.copy(picture = TrackIdentity())
            val byLabel = LinkRelookup(Finder { igNoIds }, canJoin = { false }).find(igLabelSource, wantSound = false)!!
            assertEquals(igFreshUrl, byLabel.picture.url)
            assertNull(byLabel.sound)

            // Unsized silent direct video ("Video"): format-ID path and label-fallback path.
            val unsizedChoice = FormatSelector.choices(unsized, canMerge = false).single()
            assertEquals("Video", unsizedChoice.label)
            val unsizedFreshUrl = "https://cdn.example/silent-high-fresh.mp4"
            val unsizedFresh = unsized.copy(
                formats = unsized.formats.map { if (it.id == "mp4-high") it.copy(url = unsizedFreshUrl) else it },
            )
            val unsizedRequest = unsizedChoice.toDownloadRequest(unsized, pageUrl = unsized.pageUrl!!, usedSignIn = false)
            val unsizedLookup = requireNotNull(unsizedRequest.lookup)
            val unsizedById = LinkRelookup(Finder { unsizedFresh }, canJoin = { false })
                .find(unsizedLookup, wantSound = false)!!
            assertEquals(unsizedFreshUrl, unsizedById.picture.url)
            assertNull(unsizedById.sound)

            val unsizedNoIds = unsizedFresh.copy(
                formats = unsizedFresh.formats.map { it.copy(formatId = null, exactSize = null) },
            )
            val unsizedLabelSource = unsizedLookup.copy(picture = TrackIdentity())
            val unsizedByLabel = LinkRelookup(Finder { unsizedNoIds }, canJoin = { false })
                .find(unsizedLabelSource, wantSound = false)!!
            assertEquals(unsizedFreshUrl, unsizedByLabel.picture.url)
            assertNull(unsizedByLabel.sound)

            // Guard: silent direct video never refreshes to a silent HLS manifest.
            val silentManifest = ig.formats.first { it.id == "ig-1080" }.copy(
                protocol = "m3u8_native",
                url = "https://scontent.cdninstagram.com/v/ig-1080.m3u8",
            )
            assertNull(LinkRelookup(Finder { ig.copy(formats = listOf(silentManifest)) }, canJoin = { true }).find(igLookup, wantSound = false))
            assertNull(
                LinkRelookup(Finder { ig.copy(formats = listOf(silentManifest.copy(formatId = null))) }, canJoin = { true })
                    .find(igLabelSource, wantSound = false),
            )

            // Guard: a merge task (wantSound = true) whose audio track disappears is still rejected on both paths.
            val mergeByIdSource = LookupSource(page, choice = "1080p", picture = picture.identity(), sound = sound.identity())
            assertNull(relookup(Finder { media(picture) }).find(mergeByIdSource, wantSound = true))
            val mergeByLabelSource = LookupSource(page, choice = "1080p", picture = TrackIdentity(), sound = TrackIdentity())
            assertNull(
                relookup(Finder { media(picture.copy(formatId = null, exactSize = null)) })
                    .find(mergeByLabelSource, wantSound = true),
            )
        }

    @Test
    fun `silent direct video completes through first start 403 refresh, Try again, and restored-after-restart resume`() =
        runBlocking {
            val cases = SharedFixtures.load("media-parity.json").obj("format_selection")
            val ig = PlatformMedia.parse(cases.obj("silent_instagram_reel").toJsonString())
            val payload = ByteArray(1024) { (it % 251).toByte() }
            val allowFresh = java.util.concurrent.atomic.AtomicBoolean(true)
            val server = okhttp3.mockwebserver.MockWebServer()
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                    return when {
                        request.path == "/expired.mp4" -> okhttp3.mockwebserver.MockResponse().setResponseCode(403)
                        request.path == "/fresh.mp4" && !allowFresh.get() ->
                            okhttp3.mockwebserver.MockResponse().setResponseCode(403)
                        request.path == "/fresh.mp4" -> okhttp3.mockwebserver.MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "video/mp4")
                            .setHeader("Accept-Ranges", "bytes")
                            .setBody(okio.Buffer().write(payload))
                        else -> okhttp3.mockwebserver.MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()
            val context = org.robolectric.RuntimeEnvironment.getApplication()
            val db = androidx.room.Room.inMemoryDatabaseBuilder(
                context,
                com.chaya.app.database.ChayaDatabase::class.java,
            ).allowMainThreadQueries().build()
            val expiredUrl = server.url("/expired.mp4").toString()
            val freshUrl = server.url("/fresh.mp4").toString()
            val initialMedia = ig.copy(
                formats = ig.formats.map {
                    if (it.id == "ig-1080") it.copy(url = expiredUrl, formatId = null, exactSize = null) else it
                },
            )
            val freshMedia = ig.copy(
                formats = ig.formats.map {
                    if (it.id == "ig-1080") it.copy(url = freshUrl, formatId = null, exactSize = null) else it
                },
            )
            val choice = FormatSelector.choices(initialMedia, canMerge = false).first()
            val request = choice.toDownloadRequest(initialMedia, pageUrl = initialMedia.pageUrl!!, usedSignIn = false)

            val manager = com.chaya.app.download.DownloadManager(
                context = context,
                dao = db.downloadDao(),
                downloader = com.chaya.app.download.HttpDownloader(chunkBytesFor = { null }),
                relookup = LinkRelookup(Finder { freshMedia }, canJoin = { false }),
            )
            var restarted: com.chaya.app.download.DownloadManager? = null
            try {
                manager.restore()

                // 1. First start hits 403 -> automatic label-fallback relookup selects silent direct MP4 -> completes.
                manager.startDownload(request)
                val completedFirst = withTimeout(5_000) {
                    manager.downloads.first { list ->
                        list.any { it.state == com.chaya.app.download.DownloadState.COMPLETED }
                    }.first { it.state == com.chaya.app.download.DownloadState.COMPLETED }
                }
                assertEquals(payload.size.toLong(), completedFirst.downloadedBytes)

                // 2. Try again after failure: first fails with 403, then Try again refreshes and completes.
                allowFresh.set(false)
                manager.startDownload(request.copy(title = "Silent Retry", fileName = "Silent Retry.mp4"))
                val failedForRetry = withTimeout(5_000) {
                    manager.downloads.first { list ->
                        list.any { it.title == "Silent Retry" && it.state == com.chaya.app.download.DownloadState.FAILED }
                    }.first { it.title == "Silent Retry" }
                }
                allowFresh.set(true)
                manager.resumeDownload(failedForRetry.id)
                val completedRetry = withTimeout(5_000) {
                    manager.downloads.first { list ->
                        list.any { it.id == failedForRetry.id && it.state == com.chaya.app.download.DownloadState.COMPLETED }
                    }.first { it.id == failedForRetry.id }
                }
                assertEquals(payload.size.toLong(), completedRetry.downloadedBytes)

                // 3. Restored after restart: insert a paused/failed silent task from DB, restore a new DownloadManager, resume.
                allowFresh.set(false)
                manager.startDownload(request.copy(title = "Silent Restart", fileName = "Silent Restart.mp4"))
                val beforeRestart = withTimeout(5_000) {
                    manager.downloads.first { list ->
                        list.any { it.title == "Silent Restart" && it.state == com.chaya.app.download.DownloadState.FAILED }
                    }.first { it.title == "Silent Restart" }
                }
                manager.drainBackgroundWork()

                allowFresh.set(true)
                restarted = com.chaya.app.download.DownloadManager(
                    context = context,
                    dao = db.downloadDao(),
                    downloader = com.chaya.app.download.HttpDownloader(chunkBytesFor = { null }),
                    relookup = LinkRelookup(Finder { freshMedia }, canJoin = { false }),
                )
                restarted.restore()
                withTimeout(5_000) {
                    restarted.downloads.first { list -> list.any { it.id == beforeRestart.id } }
                }
                restarted.resumeDownload(beforeRestart.id)
                val completedAfterRestart = withTimeout(5_000) {
                    restarted.downloads.first { list ->
                        list.any { it.id == beforeRestart.id && it.state == com.chaya.app.download.DownloadState.COMPLETED }
                    }.first { it.id == beforeRestart.id }
                }
                assertEquals(payload.size.toLong(), completedAfterRestart.downloadedBytes)
            } finally {
                restarted?.drainBackgroundWork()
                manager.drainBackgroundWork()
                server.shutdown()
                db.close()
                File(context.filesDir, "downloads").deleteRecursively()
            }
        }
}
