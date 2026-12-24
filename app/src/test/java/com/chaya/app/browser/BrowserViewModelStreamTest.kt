package com.chaya.app.browser

import androidx.media3.common.C
import androidx.media3.common.StreamKey
import androidx.media3.common.util.UnstableApi
import com.chaya.app.detection.MediaNamer
import com.chaya.app.model.DetectedMedia
import com.chaya.app.model.DetectionSource
import com.chaya.app.streaming.StreamTrack
import com.chaya.app.ui.components.QualityPickerState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

/**
 * Verifies stream download orchestration in [BrowserViewModel]: one-tap best selection,
 * quality-picker handoff, fallback downloads, quality-based file naming, [StreamKey]
 * forwarding, `refererUrl` preservation, and stale-page error suppression.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BrowserViewModelStreamTest {

    private data class EnqueuedStream(
        val media: DetectedMedia,
        val streamKeys: List<StreamKey>,
    )

    private lateinit var dispatcher: kotlinx.coroutines.test.TestDispatcher
    private lateinit var viewModel: BrowserViewModel
    private val enqueued = mutableListOf<EnqueuedStream>()

    private val pageUrl = "https://site.example/watch/123"
    private val embedReferer = "https://player.embed.example/frame/123"

    private val streamMedia = DetectedMedia(
        url = "https://cdn.example/streams/master.m3u8",
        pageUrl = pageUrl,
        mimeType = "application/vnd.apple.mpegurl",
        source = DetectionSource.XHR_FETCH,
        suggestedName = "Big Buck Bunny",
        title = "Big Buck Bunny",
        thumbnailUrl = "https://cdn.example/poster.jpg",
        refererUrl = embedReferer,
    )

    @Before
    fun setUp() {
        dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        enqueued.clear()
        viewModel = BrowserViewModel(RuntimeEnvironment.getApplication())
        viewModel.enqueueStreamDownload = { media, streamKeys ->
            enqueued += EnqueuedStream(media, streamKeys)
        }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `downloadStreamBest routes through readQualities, picks best video and audio, preserves refererUrl, and names file`() {
        viewModel.onPageStarted(pageUrl)
        var parsedMedia: DetectedMedia? = null
        val key1080 = StreamKey(0, 0, 0)
        val key720 = StreamKey(0, 0, 1)
        val keyAudioEn = StreamKey(0, 1, 0)
        val keyAudioFr = StreamKey(0, 1, 1)

        viewModel.readQualities = { media ->
            parsedMedia = media
            Result.success(
                listOf(
                    videoTrack(height = 1080, keys = listOf(key1080)),
                    videoTrack(height = 720, keys = listOf(key720)),
                    audioTrack(label = "English", keys = listOf(keyAudioEn), selected = true),
                    audioTrack(label = "French", keys = listOf(keyAudioFr), selected = true),
                ),
            )
        }

        val startedLabels = mutableListOf<String?>()
        viewModel.downloadStreamBest(streamMedia) { label -> startedLabels += label }
        dispatcher.scheduler.runCurrent()

        assertEquals(streamMedia, parsedMedia)
        assertEquals(embedReferer, parsedMedia?.refererUrl)
        assertEquals(listOf("1080p"), startedLabels)
        assertEquals(1, enqueued.size)

        val downloaded = enqueued.single()
        assertEquals(streamMedia.url, downloaded.media.url)
        assertEquals(pageUrl, downloaded.media.pageUrl)
        assertEquals(DetectionSource.MANIFEST, downloaded.media.source)
        assertEquals(1080, downloaded.media.qualityHeight)
        assertEquals(MediaNamer.fileBaseName("Big Buck Bunny", 1080), downloaded.media.suggestedName)
        assertEquals(embedReferer, downloaded.media.refererUrl)
        assertEquals(listOf(key1080, keyAudioEn), downloaded.streamKeys)
        assertNull(viewModel.uiState.value.qualityPickerState)
    }

    @Test
    fun `downloadStreamBest with empty stream keys and unknown height enqueues default download and reports null label`() {
        viewModel.onPageStarted(pageUrl)
        viewModel.readQualities = {
            Result.success(
                listOf(
                    videoTrack(height = 0, keys = emptyList()),
                ),
            )
        }

        val startedLabels = mutableListOf<String?>()
        viewModel.downloadStreamBest(streamMedia.copy(suggestedName = null)) { startedLabels += it }
        dispatcher.scheduler.runCurrent()

        assertEquals(listOf<String?>(null), startedLabels)
        assertEquals(1, enqueued.size)
        val downloaded = enqueued.single()
        assertTrue(downloaded.streamKeys.isEmpty())
        assertNull(downloaded.media.qualityHeight)
        assertNull(downloaded.media.suggestedName)
        assertEquals(embedReferer, downloaded.media.refererUrl)
    }

    @Test
    fun `downloadStreamBest opens error picker on active page when readQualities fails`() {
        viewModel.onPageStarted(pageUrl)
        viewModel.readQualities = { Result.failure(IOException("Manifest unavailable")) }

        var onStartedCalled = false
        viewModel.downloadStreamBest(streamMedia) { onStartedCalled = true }
        dispatcher.scheduler.runCurrent()

        assertTrue(enqueued.isEmpty())
        assertTrue(!onStartedCalled)
        val error = viewModel.uiState.value.qualityPickerState as QualityPickerState.Error
        assertEquals("Manifest unavailable", error.message)
        assertEquals(streamMedia.url, error.url)
        assertEquals(streamMedia.mimeType, error.mimeType)
        assertEquals(streamMedia.suggestedName, error.suggestedName)
        assertEquals(streamMedia.title, error.title)
        assertEquals(streamMedia.thumbnailUrl, error.thumbnailUrl)
    }

    @Test
    fun `downloadStreamBest suppresses error picker if page navigates before readQualities fails`() {
        viewModel.onPageStarted(pageUrl)
        val deferred = CompletableDeferred<Result<List<StreamTrack>>>()
        viewModel.readQualities = { deferred.await() }

        viewModel.downloadStreamBest(streamMedia)
        dispatcher.scheduler.runCurrent()

        viewModel.onPageStarted("https://other.example/page")
        deferred.complete(Result.failure(IOException("Late manifest failure")))
        dispatcher.scheduler.runCurrent()

        assertTrue(enqueued.isEmpty())
        assertNull(viewModel.uiState.value.qualityPickerState)
        assertNull(viewModel.uiState.value.sheet)
    }

    @Test
    fun `downloadStreamBest suppresses error picker if navigation is invalidated before readQualities fails`() {
        viewModel.onPageStarted(pageUrl)
        val deferred = CompletableDeferred<Result<List<StreamTrack>>>()
        viewModel.readQualities = { deferred.await() }

        viewModel.downloadStreamBest(streamMedia)
        dispatcher.scheduler.runCurrent()

        viewModel.onNavigationInvalidated()
        deferred.complete(Result.failure(IOException("Invalidated manifest failure")))
        dispatcher.scheduler.runCurrent()

        assertTrue(enqueued.isEmpty())
        assertNull(viewModel.uiState.value.qualityPickerState)
    }

    @Test
    fun `downloadStream dismisses picker, names file for chosen height, and filters muxed audio keys`() {
        viewModel.onPageStarted(pageUrl)
        val video720Key = StreamKey(0, 0, 1)
        val muxedAudioKey = StreamKey(0, 0, 2)
        val separateAudioKey = StreamKey(0, 1, 0)
        val tracks = listOf(
            videoTrack(height = 1080, keys = listOf(StreamKey(0, 0, 0))),
            videoTrack(height = 720, keys = listOf(video720Key)),
            audioTrack(label = "Muxed", keys = listOf(muxedAudioKey)),
            audioTrack(label = "English", keys = listOf(separateAudioKey)),
        )
        viewModel.readQualities = { Result.success(tracks) }

        viewModel.analyzeStream(streamMedia)
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.qualityPickerState is QualityPickerState.Ready)

        viewModel.downloadStream(
            listOf(
                videoTrack(height = 720, keys = listOf(video720Key)),
                audioTrack(label = "Muxed", keys = listOf(muxedAudioKey)),
                audioTrack(label = "English", keys = listOf(separateAudioKey)),
            ),
        )

        assertNull(viewModel.uiState.value.qualityPickerState)
        assertNull(viewModel.uiState.value.sheet)
        assertEquals(1, enqueued.size)

        val downloaded = enqueued.single()
        assertEquals(streamMedia.url, downloaded.media.url)
        assertEquals(pageUrl, downloaded.media.pageUrl)
        assertEquals(streamMedia.mimeType, downloaded.media.mimeType)
        assertEquals(DetectionSource.MANIFEST, downloaded.media.source)
        assertEquals(720, downloaded.media.qualityHeight)
        assertEquals(MediaNamer.fileBaseName("Big Buck Bunny", 720), downloaded.media.suggestedName)
        assertEquals(streamMedia.title, downloaded.media.title)
        assertEquals(streamMedia.thumbnailUrl, downloaded.media.thumbnailUrl)
        assertEquals(listOf(video720Key, separateAudioKey), downloaded.streamKeys)
    }

    @Test
    fun `downloadStream is a no-op when quality picker is not Ready`() {
        viewModel.onPageStarted(pageUrl)
        viewModel.downloadStream(listOf(videoTrack(height = 720, keys = listOf(StreamKey(0, 0, 0)))))
        assertTrue(enqueued.isEmpty())

        viewModel.readQualities = { Result.failure(IOException("Boom")) }
        viewModel.analyzeStream(streamMedia)
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.qualityPickerState is QualityPickerState.Error)

        viewModel.downloadStream(listOf(videoTrack(height = 720, keys = listOf(StreamKey(0, 0, 0)))))
        assertTrue(enqueued.isEmpty())
        assertTrue(viewModel.uiState.value.qualityPickerState is QualityPickerState.Error)
    }

    @Test
    fun `downloadStreamFallback dismisses error picker and enqueues default stream download`() {
        viewModel.onPageStarted(pageUrl)
        viewModel.readQualities = { Result.failure(IOException("Unsupported manifest")) }

        viewModel.analyzeStream(streamMedia)
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.qualityPickerState is QualityPickerState.Error)

        viewModel.downloadStreamFallback()

        assertNull(viewModel.uiState.value.qualityPickerState)
        assertNull(viewModel.uiState.value.sheet)
        assertEquals(1, enqueued.size)

        val downloaded = enqueued.single()
        assertEquals(streamMedia.url, downloaded.media.url)
        assertEquals(pageUrl, downloaded.media.pageUrl)
        assertEquals(streamMedia.mimeType, downloaded.media.mimeType)
        assertEquals(DetectionSource.MANIFEST, downloaded.media.source)
        assertEquals(streamMedia.suggestedName, downloaded.media.suggestedName)
        assertEquals(streamMedia.title, downloaded.media.title)
        assertEquals(streamMedia.thumbnailUrl, downloaded.media.thumbnailUrl)
        assertTrue(downloaded.streamKeys.isEmpty())
    }

    @Test
    fun `downloadStreamFallback is a no-op when quality picker is not Error`() {
        viewModel.onPageStarted(pageUrl)
        viewModel.downloadStreamFallback()
        assertTrue(enqueued.isEmpty())

        viewModel.readQualities = { Result.success(listOf(videoTrack(height = 720, keys = listOf(StreamKey(0, 0, 0))))) }
        viewModel.analyzeStream(streamMedia)
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.qualityPickerState is QualityPickerState.Ready)

        viewModel.downloadStreamFallback()
        assertTrue(enqueued.isEmpty())
        assertTrue(viewModel.uiState.value.qualityPickerState is QualityPickerState.Ready)
    }

    private fun videoTrack(height: Int, keys: List<StreamKey>) = StreamTrack(
        rendererType = C.TRACK_TYPE_VIDEO,
        label = if (height > 0) "${height}p" else "Video",
        streamKeys = keys,
        height = height,
    )

    private fun audioTrack(label: String, keys: List<StreamKey>, selected: Boolean = true) = StreamTrack(
        rendererType = C.TRACK_TYPE_AUDIO,
        label = label,
        streamKeys = keys,
        selected = selected,
    )
}
