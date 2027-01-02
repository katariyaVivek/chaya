package com.chaya.app.browser

import com.chaya.app.ChayaApplication
import com.chaya.app.download.QualityCap
import com.chaya.app.model.DetectedMedia
import com.chaya.app.model.DetectionSource
import com.chaya.app.platform.LinkFinder
import com.chaya.app.platform.LinkState
import com.chaya.app.platform.PlatformFormatFixtures
import com.chaya.app.platform.PlatformLinks
import com.chaya.app.platform.PlatformMatcher
import com.chaya.app.platform.PlatformMedia
import com.chaya.app.platform.PlaylistKind
import com.chaya.app.platform.PlaylistLinks
import com.chaya.app.platform.PlaylistListing
import com.chaya.app.platform.PlaylistState
import com.chaya.app.platform.PlaylistVideo
import com.chaya.app.platform.SignIn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BrowserViewModelPlaylistTest {

    private lateinit var app: ChayaApplication
    private lateinit var scope: CoroutineScope
    private lateinit var workDir: File

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication() as ChayaApplication
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        workDir = Files.createTempDirectory("chaya-vm-pl").toFile()
    }

    @After
    fun tearDown() {
        scope.cancel()
        workDir.deleteRecursively()
    }

    private fun fakeMedia(url: String) = PlatformMedia(
        id = "dQw4w9WgXcQ",
        title = "Single Video",
        author = "Channel",
        durationSeconds = 120.0,
        thumbnailUrl = null,
        pageUrl = url,
        extractor = "Youtube",
        isLive = false,
        formats = listOf(
            PlatformFormatFixtures.format(
                id = "1080",
                url = "https://cdn.example/1080.mp4",
                ext = "mp4",
                width = 1920,
                height = 1080,
                vcodec = "avc1",
                acodec = "mp4a",
            )
        ),
    )

    @Test
    fun `pasted and shared playlist or channel links open the playlist picker sheet`() = runBlocking {
        val listedUrls = mutableListOf<String>()
        val playlistLinks = PlaylistLinks(
            scope = scope,
            listing = PlaylistListing { url, out, _ ->
                listedUrls += url
                out.writeText(
                    """{"id":"v1","title":"Video One","duration":60,"thumbnail":null,"url":"https://www.youtube.com/watch?v=v1"}""" + "\n"
                )
                """{"count":1,"skipped":0,"title":"Demo List"}"""
            },
            workDir = workDir,
            pollIntervalMs = 15L,
        )
        val links = PlatformLinks(scope, LinkFinder { url, _ -> fakeMedia(url) }, SignIn.None)
        val vm = BrowserViewModel(app, links = links, signIn = SignIn.None, playlistLinks = playlistLinks)

        assertTrue(vm.openLink("https://www.youtube.com/playlist?list=PLabc123"))
        assertEquals(BrowserSheet.Playlist, vm.uiState.value.sheet)
        assertNull(vm.watchPlaylist.value)
        withTimeout(3_000) { vm.playlistState.first { it is PlaylistState.Ready } }
        assertEquals("https://www.youtube.com/playlist?list=PLabc123", listedUrls.last())

        // Shared sentence containing a YouTube channel link.
        assertTrue(vm.openLink("Check out this channel https://www.youtube.com/@veritasium"))
        assertEquals(BrowserSheet.Playlist, vm.uiState.value.sheet)
        assertEquals(PlaylistKind.CHANNEL, vm.uiState.value.playlist?.kind)
    }

    @Test
    fun `watch with list starts single-video lookup immediately and offers switching to whole playlist`() = runBlocking {
        var singleLookups = 0
        var playlistCalls = 0
        val links = PlatformLinks(
            scope = scope,
            finder = LinkFinder { url, _ ->
                singleLookups++
                fakeMedia(url)
            },
            signIn = SignIn.None,
        )
        val playlistLinks = PlaylistLinks(
            scope = scope,
            listing = PlaylistListing { _, out, _ ->
                playlistCalls++
                out.writeText(
                    """{"id":"v1","title":"First","duration":45,"thumbnail":null,"url":"https://www.youtube.com/watch?v=v1"}""" + "\n"
                )
                """{"count":1,"skipped":0,"title":"Full List"}"""
            },
            workDir = workDir,
            pollIntervalMs = 15L,
        )
        val vm = BrowserViewModel(app, links = links, signIn = SignIn.None, playlistLinks = playlistLinks)

        val watchUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PLwatch123"
        assertTrue(vm.openLink(watchUrl))
        assertEquals(BrowserSheet.Link, vm.uiState.value.sheet)
        assertNotNull(vm.watchPlaylist.value)
        assertEquals(PlaylistKind.WATCH_PLAYLIST, vm.watchPlaylist.value?.kind)
        withTimeout(3_000) { vm.linkState.first { it is LinkState.Found } }
        assertEquals(1, singleLookups)
        assertEquals(0, playlistCalls)

        // Switching to whole playlist opens BrowserSheet.Playlist and starts listing.
        vm.openPlaylist(vm.watchPlaylist.value!!)
        assertEquals(BrowserSheet.Playlist, vm.uiState.value.sheet)
        assertNull(vm.watchPlaylist.value)
        withTimeout(3_000) { vm.playlistState.first { it is PlaylistState.Ready } }
        assertEquals(1, playlistCalls)
    }

    @Test
    fun `dismissing playlist sheet stops listing through stop_path`() = runBlocking {
        val stopObserved = CompletableDeferred<File>()
        val hold = CompletableDeferred<Unit>()
        val playlistLinks = PlaylistLinks(
            scope = scope,
            listing = PlaylistListing { _, _, stop ->
                stopObserved.complete(stop)
                hold.await()
                """{"stopped":true,"count":0,"skipped":0,"title":null}"""
            },
            workDir = workDir,
            pollIntervalMs = 15L,
        )
        val links = PlatformLinks(scope, LinkFinder { url, _ -> fakeMedia(url) }, SignIn.None)
        val vm = BrowserViewModel(app, links = links, signIn = SignIn.None, playlistLinks = playlistLinks)

        vm.openLink("https://www.youtube.com/playlist?list=PLcancel99")
        val stopFile = withTimeout(3_000) { stopObserved.await() }

        vm.dismissPlaylistSheet()

        assertTrue(stopFile.exists())
        assertNull(vm.uiState.value.sheet)
        assertEquals(PlaylistState.Idle, vm.playlistState.value)
        hold.complete(Unit)
        Unit
    }

    @Test
    fun `savePlaylistVideos closes sheet and calls onStarted with count`() {
        val playlistLinks = PlaylistLinks(
            scope = scope,
            listing = PlaylistListing { _, _, _ -> """{"count":0,"skipped":0,"title":null}""" },
            workDir = workDir,
            pollIntervalMs = 15L,
        )
        val links = PlatformLinks(scope, LinkFinder { url, _ -> fakeMedia(url) }, SignIn.None)
        val vm = BrowserViewModel(app, links = links, signIn = SignIn.None, playlistLinks = playlistLinks)

        val videos = listOf(
            PlaylistVideo("id1", "First", 90L),
            PlaylistVideo("id2", "Second", 180L),
        )
        var startedCount = 0
        vm.savePlaylistVideos(videos, QualityCap.UP_TO_1080P, makeSubtitles = true) { startedCount = it }

        assertEquals(2, startedCount)
        assertNull(vm.uiState.value.sheet)
        assertEquals(PlaylistState.Idle, vm.playlistState.value)
    }

    private class ActiveListing(
        val vm: BrowserViewModel,
        val stopFile: File,
        private val hold: CompletableDeferred<Unit>,
    ) {
        fun release() {
            hold.complete(Unit)
        }
    }

    private suspend fun openBlockingPlaylist(
        pageUrl: String? = null,
        playlistUrl: String = "https://www.youtube.com/playlist?list=PLcancel99",
    ): ActiveListing {
        val stopObserved = CompletableDeferred<File>()
        val hold = CompletableDeferred<Unit>()
        val playlistLinks = PlaylistLinks(
            scope = scope,
            listing = PlaylistListing { _, _, stop ->
                stopObserved.complete(stop)
                hold.await()
                """{"stopped":true,"count":0,"skipped":0,"title":null}"""
            },
            workDir = workDir,
            pollIntervalMs = 15L,
        )
        val links = PlatformLinks(scope, LinkFinder { url, _ -> fakeMedia(url) }, SignIn.None)
        val vm = BrowserViewModel(app, links = links, signIn = SignIn.None, playlistLinks = playlistLinks)
        if (pageUrl != null) {
            vm.onPageStarted(pageUrl)
            if (PlatformMatcher.matchPlaylist(pageUrl) != null) {
                vm.togglePlaylistSheet()
            } else {
                vm.openLink(playlistUrl)
            }
        } else {
            vm.openLink(playlistUrl)
        }
        val stopFile = withTimeout(3_000) { stopObserved.await() }
        assertEquals(BrowserSheet.Playlist, vm.uiState.value.sheet)
        assertFalse(stopFile.exists())
        return ActiveListing(vm, stopFile, hold)
    }

    @Test
    fun `switching to a loaded tab stops the playlist listing`() = runBlocking {
        val active = openBlockingPlaylist()
        try {
            val loadedTab = BrowserUiState(
                navigationGeneration = 42L,
                url = "https://example.com/article",
                homeVisible = false,
            )
            active.vm.switchTab(loadedTab, canGoBack = false, canGoForward = false)

            assertTrue(active.stopFile.exists())
            assertNull(active.vm.uiState.value.sheet)
            assertEquals(PlaylistState.Idle, active.vm.playlistState.value)
        } finally {
            active.release()
        }
    }

    @Test
    fun `invalidating navigation stops the playlist listing`() = runBlocking {
        val active = openBlockingPlaylist()
        try {
            active.vm.onNavigationInvalidated()

            assertTrue(active.stopFile.exists())
            assertNull(active.vm.uiState.value.sheet)
            assertEquals(PlaylistState.Idle, active.vm.playlistState.value)
        } finally {
            active.release()
        }
    }

    @Test
    fun `starting a new page stops the playlist listing`() = runBlocking {
        val active = openBlockingPlaylist()
        try {
            active.vm.onPageStarted("https://example.com/next")

            assertTrue(active.stopFile.exists())
            assertNull(active.vm.uiState.value.sheet)
            assertEquals(PlaylistState.Idle, active.vm.playlistState.value)
        } finally {
            active.release()
        }
    }

    @Test
    fun `in-page address change away from playlist stops the playlist listing`() = runBlocking {
        val active = openBlockingPlaylist(pageUrl = "https://www.youtube.com/playlist?list=PLpage123")
        try {
            active.vm.onPageAddressChanged("https://www.youtube.com/watch?v=dQw4w9WgXcQ")

            assertTrue(active.stopFile.exists())
            assertNull(active.vm.uiState.value.sheet)
            assertEquals(PlaylistState.Idle, active.vm.playlistState.value)
        } finally {
            active.release()
        }
    }

    @Test
    fun `notification rationale stops the playlist listing while keeping the chosen selection`() = runBlocking {
        val active = openBlockingPlaylist()
        try {
            val chosen = listOf(
                PlaylistVideo("id1", "First", 90L),
                PlaylistVideo("id2", "Second", 180L),
            )
            val asked = AskedDownload.PlaylistSelection(
                videos = chosen,
                quality = QualityCap.UP_TO_720P,
                makeSubtitles = true,
            )

            active.vm.askAboutNotifications(asked)

            assertTrue(active.stopFile.exists())
            assertEquals(PlaylistState.Idle, active.vm.playlistState.value)
            assertEquals(BrowserSheet.Notifications(asked), active.vm.uiState.value.sheet)

            val answered = active.vm.answerNotifications() as? AskedDownload.PlaylistSelection
            assertEquals(asked, answered)

            var startedCount = 0
            active.vm.savePlaylistVideos(
                videos = answered!!.videos,
                quality = answered.quality,
                makeSubtitles = answered.makeSubtitles,
            ) { startedCount = it }
            assertEquals(2, startedCount)
            assertNull(active.vm.uiState.value.sheet)
        } finally {
            active.release()
        }
    }

    @Test
    fun `openLink replacing playlist with video or profile stops the playlist listing`() = runBlocking {
        val videoCase = openBlockingPlaylist()
        try {
            assertTrue(videoCase.vm.openLink("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
            assertTrue(videoCase.stopFile.exists())
            assertEquals(BrowserSheet.Link, videoCase.vm.uiState.value.sheet)
            assertEquals(PlaylistState.Idle, videoCase.vm.playlistState.value)
        } finally {
            videoCase.release()
        }

        val profileCase = openBlockingPlaylist()
        try {
            assertTrue(profileCase.vm.openLink("https://www.instagram.com/nasa/"))
            assertTrue(profileCase.stopFile.exists())
            assertEquals(BrowserSheet.Profile, profileCase.vm.uiState.value.sheet)
            assertEquals(PlaylistState.Idle, profileCase.vm.playlistState.value)
        } finally {
            profileCase.release()
        }
    }

    @Test
    fun `toggleMediaSheet stops the playlist listing`() = runBlocking {
        val active = openBlockingPlaylist()
        try {
            active.vm.toggleMediaSheet()

            assertTrue(active.stopFile.exists())
            assertEquals(BrowserSheet.Media, active.vm.uiState.value.sheet)
            assertEquals(PlaylistState.Idle, active.vm.playlistState.value)
        } finally {
            active.release()
        }
    }

    @Test
    fun `openAdBlockSheet stops the playlist listing`() = runBlocking {
        val active = openBlockingPlaylist()
        try {
            active.vm.openAdBlockSheet()

            assertTrue(active.stopFile.exists())
            assertEquals(BrowserSheet.AdBlock, active.vm.uiState.value.sheet)
            assertEquals(PlaylistState.Idle, active.vm.playlistState.value)
        } finally {
            active.release()
        }
    }

    @Test
    fun `toggleProfileSheet stops the playlist listing`() = runBlocking {
        val active = openBlockingPlaylist(pageUrl = "https://www.instagram.com/nasa/")
        try {
            active.vm.toggleProfileSheet()

            assertTrue(active.stopFile.exists())
            assertEquals(BrowserSheet.Profile, active.vm.uiState.value.sheet)
            assertEquals(PlaylistState.Idle, active.vm.playlistState.value)
        } finally {
            active.release()
        }
    }

    @Test
    fun `toggleLinkSheet stops the playlist listing`() = runBlocking {
        val active = openBlockingPlaylist()
        try {
            active.vm.toggleLinkSheet()

            assertTrue(active.stopFile.exists())
            assertEquals(BrowserSheet.Link, active.vm.uiState.value.sheet)
            assertEquals(PlaylistState.Idle, active.vm.playlistState.value)
        } finally {
            active.release()
        }
    }

    @Test
    fun `analyzeStream stops the playlist listing`() = runBlocking {
        val active = openBlockingPlaylist()
        try {
            active.vm.readQualities = { Result.success(emptyList()) }
            val stream = DetectedMedia(
                url = "https://cdn.example/live/master.m3u8",
                pageUrl = "https://example.com",
                mimeType = "application/vnd.apple.mpegurl",
                source = DetectionSource.NETWORK,
            )
            active.vm.analyzeStream(stream)

            assertTrue(active.stopFile.exists())
            assertTrue(active.vm.uiState.value.sheet is BrowserSheet.Quality)
            assertEquals(PlaylistState.Idle, active.vm.playlistState.value)
        } finally {
            active.release()
        }
    }

    @Test
    fun `downloadStreamBest failure sheet stops the playlist listing`() = runBlocking {
        val active = openBlockingPlaylist()
        try {
            active.vm.readQualities = { Result.failure(IOException("Manifest unreadable")) }
            val stream = DetectedMedia(
                url = "https://cdn.example/live/master.m3u8",
                pageUrl = "https://example.com",
                mimeType = "application/vnd.apple.mpegurl",
                source = DetectionSource.NETWORK,
            )
            active.vm.downloadStreamBest(stream)
            withTimeout(3_000) {
                active.vm.uiState.first { it.sheet is BrowserSheet.Quality }
            }

            assertTrue(active.stopFile.exists())
            assertEquals(PlaylistState.Idle, active.vm.playlistState.value)
        } finally {
            active.release()
        }
    }

    @Test
    fun `opening another playlist stops the previous listing without stopping the new one`() = runBlocking {
        val firstStop = CompletableDeferred<File>()
        val firstHold = CompletableDeferred<Unit>()
        val secondStop = CompletableDeferred<File>()
        var callCount = 0
        val playlistLinks = PlaylistLinks(
            scope = scope,
            listing = PlaylistListing { url, out, stop ->
                callCount++
                if (callCount == 1) {
                    firstStop.complete(stop)
                    firstHold.await()
                    """{"stopped":true,"count":0,"skipped":0,"title":null}"""
                } else {
                    secondStop.complete(stop)
                    out.writeText(
                        """{"id":"v2","title":"Second List Video","duration":75,"thumbnail":null,"url":"$url"}""" + "\n"
                    )
                    """{"count":1,"skipped":0,"title":"Second List"}"""
                }
            },
            workDir = workDir,
            pollIntervalMs = 15L,
        )
        val links = PlatformLinks(scope, LinkFinder { url, _ -> fakeMedia(url) }, SignIn.None)
        val vm = BrowserViewModel(app, links = links, signIn = SignIn.None, playlistLinks = playlistLinks)

        try {
            assertTrue(vm.openLink("https://www.youtube.com/playlist?list=PLfirst"))
            val firstStopFile = withTimeout(3_000) { firstStop.await() }

            assertTrue(vm.openLink("https://www.youtube.com/playlist?list=PLsecond"))
            val secondStopFile = withTimeout(3_000) { secondStop.await() }
            val ready = withTimeout(3_000) { vm.playlistState.first { it is PlaylistState.Ready } } as PlaylistState.Ready

            assertTrue(firstStopFile.exists())
            assertFalse(secondStopFile.exists())
            assertEquals(BrowserSheet.Playlist, vm.uiState.value.sheet)
            assertEquals("Second List", ready.title)
        } finally {
            firstHold.complete(Unit)
        }
    }
}
