package com.chaya.app.browser

import com.chaya.app.ChayaApplication
import com.chaya.app.download.QualityCap
import com.chaya.app.platform.LinkFinder
import com.chaya.app.platform.LinkState
import com.chaya.app.platform.PlatformFormatFixtures
import com.chaya.app.platform.PlatformLinks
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
}
