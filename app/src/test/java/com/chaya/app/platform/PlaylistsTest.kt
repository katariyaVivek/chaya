package com.chaya.app.platform

import com.chaya.app.download.DeferredLookupException
import com.chaya.app.download.DeferredResolution
import com.chaya.app.download.QualityCap
import com.chaya.app.subtitles.SubtitlePipeline
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PlaylistsTest {

    private fun choice(label: String, quality: Int?, audioOnly: Boolean = false) = PlatformChoice(
        label = label,
        detail = "",
        quality = quality,
        file = PlatformFormatFixtures.format(
            id = label,
            ext = if (audioOnly) "m4a" else "mp4",
            width = if (audioOnly) null else 1920,
            height = quality,
        ),
        audioToMerge = null,
        isAudioOnly = audioOnly,
    )

    // ---- QualityCap.pick ---- //

    @Test
    fun `QualityCap pick matches Best, 1080p, 720p, and Audio only`() {
        val choices = listOf(
            choice("2160p", 2160),
            choice("1080p", 1080),
            choice("720p", 720),
            choice("360p", 360),
            choice("Audio only", null, audioOnly = true),
        )
        assertEquals("2160p", QualityCap.BEST.pick(choices)?.label)
        assertEquals("1080p", QualityCap.UP_TO_1080P.pick(choices)?.label)
        assertEquals("720p", QualityCap.UP_TO_720P.pick(choices)?.label)
        assertEquals("Audio only", QualityCap.AUDIO_ONLY.pick(choices)?.label)
    }

    @Test
    fun `QualityCap falls back to lowest video when every video exceeds ceiling`() {
        val choices = listOf(
            choice("2160p", 2160),
            choice("1440p", 1440),
            choice("Audio only", null, audioOnly = true),
        )
        assertEquals("1440p", QualityCap.UP_TO_720P.pick(choices)?.label)
        assertEquals("1440p", QualityCap.UP_TO_1080P.pick(choices)?.label)
    }

    @Test
    fun `QualityCap Audio only returns null when no audio-only choice exists`() {
        val choices = listOf(choice("720p", 720))
        assertNull(QualityCap.AUDIO_ONLY.pick(choices))
    }

    // ---- PlaylistVideo parsing & duration ---- //

    @Test
    fun `PlaylistVideo parseLine reads JSONL entry and formats duration`() {
        val video = PlaylistVideo.parseLine(
            """{"id":"dQw4w9WgXcQ","title":"Sample Video","duration":213,"thumbnail":"https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg","url":"https://www.youtube.com/watch?v=dQw4w9WgXcQ"}"""
        )
        assertNotNull(video)
        assertEquals("dQw4w9WgXcQ", video!!.id)
        assertEquals("Sample Video", video.title)
        assertEquals(213L, video.durationSeconds)
        assertEquals("3:33", video.formattedDuration)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", video.url)
        assertEquals("1:05:09", PlaylistVideo.formatDuration(3909L))
        assertNull(PlaylistVideo.formatDuration(null))
    }

    // ---- PlaylistLinks streaming & stop_path ---- //

    @Test
    fun `PlaylistLinks streams partial entries and transitions to Ready`() = runBlocking {
        val dir = Files.createTempDirectory("chaya-pl-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val allowFinish = CompletableDeferred<Unit>()
        try {
            val listing = PlaylistListing { _, out, _ ->
                val partial = File("${out.absolutePath}.partial")
                partial.writeText(
                    """{"id":"vid1","title":"First video","duration":65,"thumbnail":null,"url":"https://www.youtube.com/watch?v=vid1"}""" + "\n"
                )
                allowFinish.await()
                partial.appendText(
                    """{"id":"vid2","title":"Second video","duration":120,"thumbnail":null,"url":"https://www.youtube.com/watch?v=vid2"}""" + "\n"
                )
                partial.renameTo(out)
                """{"count":2,"skipped":1,"title":"My Mix"}"""
            }
            val match = PlatformMatcher.matchPlaylist("https://www.youtube.com/playlist?list=PL123456")!!
            val controller = PlaylistLinks(scope, listing, dir, pollIntervalMs = 15L)
            controller.open(match)

            val streamed = withTimeout(3_000) {
                controller.state.first { it is PlaylistState.Listing && it.videos.size == 1 }
            } as PlaylistState.Listing
            assertEquals("First video", streamed.videos.single().title)

            allowFinish.complete(Unit)

            val ready = withTimeout(3_000) {
                controller.state.first { it is PlaylistState.Ready }
            } as PlaylistState.Ready
            assertEquals("My Mix", ready.title)
            assertEquals(1, ready.skipped)
            assertEquals(listOf("vid1", "vid2"), ready.videos.map { it.id })
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a video that is in the playlist twice is listed once, while listing and when done`() = runBlocking {
        val dir = Files.createTempDirectory("chaya-pl-twice").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val allowFinish = CompletableDeferred<Unit>()
        fun line(id: String) = """{"id":"$id","title":"Video $id","duration":65,"thumbnail":null}""" + "\n"
        try {
            val listing = PlaylistListing { _, out, _ ->
                val partial = File("${out.absolutePath}.partial")
                // Moved into place whole, so the first read sees all three lines
                File(dir, "lines").apply { writeText(line("vid1") + line("vid2") + line("vid1")) }.renameTo(partial)
                allowFinish.await()
                partial.renameTo(out)
                """{"count":3,"skipped":0,"title":"My Mix"}"""
            }
            val match = PlatformMatcher.matchPlaylist("https://www.youtube.com/playlist?list=PLtwice123")!!
            val controller = PlaylistLinks(scope, listing, dir, pollIntervalMs = 15L)
            controller.open(match)

            val streamed = withTimeout(3_000) {
                controller.state.first { it is PlaylistState.Listing && it.videos.isNotEmpty() }
            } as PlaylistState.Listing
            assertEquals(listOf("vid1", "vid2"), streamed.videos.map { it.id })

            allowFinish.complete(Unit)
            val ready = withTimeout(3_000) {
                controller.state.first { it is PlaylistState.Ready }
            } as PlaylistState.Ready
            assertEquals(listOf("vid1", "vid2"), ready.videos.map { it.id })
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `PlaylistLinks clear creates stop_path and stops active listing`() = runBlocking {
        val dir = Files.createTempDirectory("chaya-pl-stop").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val started = CompletableDeferred<File>()
        val allowReturn = CompletableDeferred<Unit>()
        try {
            val listing = PlaylistListing { _, _, stop ->
                started.complete(stop)
                allowReturn.await()
                """{"stopped":true,"count":0,"skipped":0,"title":null}"""
            }
            val match = PlatformMatcher.matchPlaylist("https://www.youtube.com/playlist?list=PLstop123")!!
            val controller = PlaylistLinks(scope, listing, dir, pollIntervalMs = 15L)
            controller.open(match)

            val stopFile = withTimeout(3_000) { started.await() }
            assertFalse(stopFile.exists())

            controller.clear()

            assertTrue("Closing the picker must create stop_path", stopFile.exists())
            assertEquals(PlaylistState.Idle, controller.state.value)
            allowReturn.complete(Unit)
            Unit
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `PlaylistLinks reports engine error as Failed`() = runBlocking {
        val dir = Files.createTempDirectory("chaya-pl-err").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val listing = PlaylistListing { _, _, _ ->
                """{"error":{"kind":"unavailable","detail":"Playlist does not exist"}}"""
            }
            val match = PlatformMatcher.matchPlaylist("https://www.youtube.com/playlist?list=PLmissing")!!
            val controller = PlaylistLinks(scope, listing, dir, pollIntervalMs = 15L)
            controller.open(match)

            val failed = withTimeout(3_000) {
                controller.state.first { it is PlaylistState.Failed }
            } as PlaylistState.Failed
            assertEquals(PlatformException.Kind.UNAVAILABLE, failed.problem.kind)
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    // ---- DeferredLinkResolver ---- //

    @Test
    fun `DeferredLinkResolver always runs signed out and picks quality cap`() = runBlocking {
        var seenCookieFile: File? = File("/should/not/stay")
        val finder = LinkFinder { url, cookieFile ->
            seenCookieFile = cookieFile
            PlatformMedia(
                id = "vid1",
                title = "Talk",
                author = "Speaker",
                durationSeconds = 60.0,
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
                    ),
                    PlatformFormatFixtures.format(
                        id = "720",
                        url = "https://cdn.example/720.mp4",
                        ext = "mp4",
                        width = 1280,
                        height = 720,
                        vcodec = "avc1",
                        acodec = "mp4a",
                    ),
                ),
            )
        }
        val resolver = DeferredLinkResolver(finder)
        val pipeline = SubtitlePipeline(makeSubtitles = true)
        val resolution = resolver.resolve(
            url = "https://www.youtube.com/watch?v=vid1",
            quality = QualityCap.UP_TO_720P,
            subtitlePipeline = pipeline,
        )
        assertNull("Deferred playlist lookups must always run signed out", seenCookieFile)
        val file = resolution as DeferredResolution.File
        assertEquals("https://cdn.example/720.mp4", file.request.url)
        assertEquals(720, file.request.qualityHeight)
        assertEquals(false, file.request.lookup?.usedSignIn)
        assertEquals(pipeline, file.request.subtitlePipeline)
    }

    @Test
    fun `DeferredLinkResolver maps PlatformException to DeferredLookupException with retryable flag`() = runBlocking {
        val privateFinder = LinkFinder { _, _ -> throw PlatformException(PlatformException.Kind.PRIVATE) }
        val networkFinder = LinkFinder { _, _ -> throw PlatformException(PlatformException.Kind.NETWORK) }

        val privateErr = runCatching {
            DeferredLinkResolver(privateFinder).resolve("https://www.youtube.com/watch?v=priv", QualityCap.BEST, null)
        }.exceptionOrNull() as DeferredLookupException
        assertFalse(privateErr.retryable)
        assertFalse(privateErr.unreachable)
        assertEquals(PlatformException.Kind.PRIVATE.message, privateErr.message)

        val networkErr = runCatching {
            DeferredLinkResolver(networkFinder).resolve("https://www.youtube.com/watch?v=net", QualityCap.BEST, null)
        }.exceptionOrNull() as DeferredLookupException
        assertTrue(networkErr.retryable)
        assertTrue(networkErr.unreachable)
    }
}
