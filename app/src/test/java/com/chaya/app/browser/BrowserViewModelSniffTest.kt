package com.chaya.app.browser

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import com.chaya.app.model.DetectedMedia
import com.chaya.app.model.DetectionSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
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
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Verifies [BrowserViewModel]'s real HTTP `HEAD` content-type sniffing against a local
 * [MockWebServer] (header forwarding, redirect refusal, navigation-driven OkHttp call
 * cancellation) and the virtual-time thorough-scan offer/request lifecycle.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BrowserViewModelSniffTest {

    private lateinit var server: MockWebServer
    private val viewModelStores = mutableListOf<ViewModelStore>()
    private val viewModels = mutableListOf<BrowserViewModel>()
    private var testDispatcher: TestDispatcher? = null

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        try {
            viewModelStores.forEach { it.clear() }
            testDispatcher?.scheduler?.runCurrent()
            runBlocking {
                withTimeout(5_000) {
                    viewModels.forEach { viewModel ->
                        viewModel.viewModelScope.coroutineContext[Job]?.children?.forEach { it.join() }
                    }
                }
            }
        } finally {
            viewModelStores.clear()
            viewModels.clear()
            testDispatcher = null
            try {
                server.shutdown()
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    @Test
    fun `verifyMediaCandidate sends HEAD with User-Agent, Cookie, and Referer and commits normalized MIME type`() =
        runBlocking {
            setMainDispatcher(UnconfinedTestDispatcher())
            val viewModel = newViewModel(
                userAgent = "ChayaTestAgent/1.0",
                cookies = { "session=secret-token" },
            )
            val pageUrl = server.url("/watch").toString()
            val mediaUrl = server.url("/xhr/clip").toString()
            server.enqueue(
                MockResponse().setHeader("Content-Type", "Video/MP4; codecs=avc1.64001f"),
            )

            val generation = viewModel.onPageStarted(pageUrl)
            val verificationJob = viewModel.launchVerification(
                candidate = DetectedMedia(
                    url = mediaUrl,
                    pageUrl = pageUrl,
                    mimeType = null,
                    source = DetectionSource.XHR_FETCH,
                ),
                navigationGeneration = generation,
            )

            val request = server.takeRequest(5, TimeUnit.SECONDS)
            assertNotNull("HEAD request never reached MockWebServer", request)
            assertEquals("HEAD", request!!.method)
            assertEquals("ChayaTestAgent/1.0", request.getHeader("User-Agent"))
            assertEquals("session=secret-token", request.getHeader("Cookie"))
            assertEquals(pageUrl, request.getHeader("Referer"))

            val state = withTimeout(5_000) {
                viewModel.uiState.first { it.detectedMedia.isNotEmpty() }
            }
            awaitVerificationJob(verificationJob)
            assertEquals(1, state.detectedMedia.size)
            assertEquals(mediaUrl, state.detectedMedia.single().url)
            assertEquals("video/mp4", state.detectedMedia.single().mimeType)
            assertFalse(state.showThoroughScan)
        }

    @Test
    fun `verifyMediaCandidate omits blank User-Agent and Cookie while keeping Referer`() = runBlocking {
        setMainDispatcher(UnconfinedTestDispatcher())
        val viewModel = newViewModel(
            userAgent = "   ",
            cookies = { "" },
        )
        val pageUrl = server.url("/watch").toString()
        val mediaUrl = server.url("/xhr/manifest").toString()
        server.enqueue(
            MockResponse().setHeader("Content-Type", "application/vnd.apple.mpegurl; charset=utf-8"),
        )

        val generation = viewModel.onPageStarted(pageUrl)
        val verificationJob = viewModel.launchVerification(
            candidate = DetectedMedia(
                url = mediaUrl,
                pageUrl = pageUrl,
                mimeType = null,
                source = DetectionSource.XHR_FETCH,
            ),
            navigationGeneration = generation,
        )

        val request = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(request)
        assertEquals("HEAD", request!!.method)
        assertNull(request.getHeader("Cookie"))
        assertEquals(pageUrl, request.getHeader("Referer"))
        // OkHttp adds its own default User-Agent only if none was supplied; verify our blank string was not sent.
        assertTrue(request.getHeader("User-Agent") != "   ")

        val state = withTimeout(5_000) {
            viewModel.uiState.first { it.detectedMedia.isNotEmpty() }
        }
        awaitVerificationJob(verificationJob)
        assertEquals("application/vnd.apple.mpegurl", state.detectedMedia.single().mimeType)
    }

    @Test
    fun `verifyMediaCandidate ignores non-XHR sources, missing pageUrl, and stale generations without issuing HTTP requests`() {
        val dispatcher = StandardTestDispatcher()
        setMainDispatcher(dispatcher)
        val viewModel = newViewModel()
        val pageUrl = server.url("/watch").toString()
        val mediaUrl = server.url("/media/item").toString()
        val generation = viewModel.onPageStarted(pageUrl)

        viewModel.verifyMediaCandidate(
            DetectedMedia(url = mediaUrl, pageUrl = pageUrl, mimeType = null, source = DetectionSource.DOM),
            generation,
        )
        viewModel.verifyMediaCandidate(
            DetectedMedia(url = mediaUrl, pageUrl = null, mimeType = null, source = DetectionSource.XHR_FETCH),
            generation,
        )
        viewModel.verifyMediaCandidate(
            DetectedMedia(url = mediaUrl, pageUrl = pageUrl, mimeType = null, source = DetectionSource.XHR_FETCH),
            generation - 1,
        )
        viewModel.verifyMediaCandidate(
            DetectedMedia(
                url = mediaUrl,
                pageUrl = server.url("/other").toString(),
                mimeType = null,
                source = DetectionSource.XHR_FETCH,
            ),
            generation,
        )
        dispatcher.scheduler.runCurrent()

        assertEquals(0, server.requestCount)
        assertTrue(viewModel.uiState.value.detectedMedia.isEmpty())
    }

    @Test
    fun `verifyMediaCandidate ignores non-media and unsuccessful HEAD responses`() = runBlocking {
        setMainDispatcher(UnconfinedTestDispatcher())
        val callEnded = ArrayDeque(listOf(CompletableDeferred<Unit>(), CompletableDeferred<Unit>()))
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .eventListener(object : EventListener() {
                override fun callEnd(call: Call) {
                    callEnded.removeFirstOrNull()?.complete(Unit)
                }
            })
            .build()
        try {
            val viewModel = newViewModel(client = client)
            val pageUrl = server.url("/watch").toString()
            val generation = viewModel.onPageStarted(pageUrl)
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json"))
            server.enqueue(MockResponse().setResponseCode(405).setHeader("Content-Type", "video/mp4"))

            val firstDone = callEnded[0]
            val firstJob = viewModel.launchVerification(
                DetectedMedia(server.url("/api").toString(), pageUrl, null, source = DetectionSource.XHR_FETCH),
                generation,
            )
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            withTimeout(5_000) { firstDone.await() }
            awaitVerificationJob(firstJob)

            val secondDone = callEnded[0]
            val secondJob = viewModel.launchVerification(
                DetectedMedia(server.url("/no-head").toString(), pageUrl, null, source = DetectionSource.XHR_FETCH),
                generation,
            )
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            withTimeout(5_000) { secondDone.await() }
            awaitVerificationJob(secondJob)

            assertTrue(viewModel.uiState.value.detectedMedia.isEmpty())
        } finally {
            client.dispatcher.executorService.shutdown()
            client.dispatcher.executorService.awaitTermination(5, TimeUnit.SECONDS)
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `verifyMediaCandidate refuses 302 redirect using default redirect-free client and never contacts second origin`() =
        runBlocking {
            setMainDispatcher(UnconfinedTestDispatcher())
            val redirectedServer = MockWebServer()
            redirectedServer.start()
            try {
                // Leave contentTypeClient null so verifyMediaCandidate exercises ContentTypeSniffer's real default client.
                val viewModel = newViewModel(
                    userAgent = "ChayaTestAgent/1.0",
                    cookies = { "origin-session=abc" },
                    client = null,
                )
                val pageUrl = server.url("/watch").toString()
                val candidateUrl = server.url("/xhr/redirect").toString()

                server.enqueue(
                    MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", redirectedServer.url("/final.mp4")),
                )
                redirectedServer.enqueue(MockResponse().setHeader("Content-Type", "video/mp4"))

                val generation = viewModel.onPageStarted(pageUrl)
                val verificationJob = viewModel.launchVerification(
                    candidate = DetectedMedia(
                        url = candidateUrl,
                        pageUrl = pageUrl,
                        mimeType = null,
                        source = DetectionSource.XHR_FETCH,
                    ),
                    navigationGeneration = generation,
                )

                val firstRequest = server.takeRequest(5, TimeUnit.SECONDS)
                assertNotNull("HEAD request never reached origin server", firstRequest)
                assertEquals("HEAD", firstRequest!!.method)
                assertEquals("origin-session=abc", firstRequest.getHeader("Cookie"))
                assertEquals(pageUrl, firstRequest.getHeader("Referer"))

                awaitVerificationJob(verificationJob)

                assertNull(
                    "redirected origin must never receive cookies or HEAD requests",
                    redirectedServer.takeRequest(200, TimeUnit.MILLISECONDS),
                )
                assertEquals(0, redirectedServer.requestCount)
                assertTrue(viewModel.uiState.value.detectedMedia.isEmpty())
            } finally {
                redirectedServer.shutdown()
            }
        }

    @Test
    fun `onPageStarted cancels an in-flight HEAD call before it can commit media`() = runBlocking {
        assertNavigationCancelsInFlightHead { viewModel ->
            viewModel.onPageStarted(server.url("/next-page").toString())
        }
    }

    @Test
    fun `onNavigationInvalidated cancels an in-flight HEAD call before it can commit media`() = runBlocking {
        assertNavigationCancelsInFlightHead { viewModel ->
            viewModel.onNavigationInvalidated()
        }
    }

    @Test
    fun `goHome cancels an in-flight HEAD call before it can commit media`() = runBlocking {
        assertNavigationCancelsInFlightHead { viewModel ->
            viewModel.goHome()
        }
    }

    @Test
    fun `onPageFinished offers thorough scan after 1500ms virtual time and request and completion are one-shot`() {
        val dispatcher = StandardTestDispatcher()
        setMainDispatcher(dispatcher)
        val viewModel = newViewModel()
        val pageUrl = "https://site.example/watch"
        val generation = viewModel.onPageStarted(pageUrl)

        viewModel.onPageFinished(pageUrl, "Watch", generation)
        dispatcher.scheduler.advanceTimeBy(1_499L)
        dispatcher.scheduler.runCurrent()
        assertFalse(viewModel.uiState.value.showThoroughScan)
        assertNull(viewModel.uiState.value.thoroughScanRequest)

        dispatcher.scheduler.advanceTimeBy(1L)
        dispatcher.scheduler.runCurrent()
        assertTrue(viewModel.uiState.value.showThoroughScan)

        viewModel.requestThoroughScan()
        val request = viewModel.uiState.value.thoroughScanRequest
        assertEquals(ThoroughScanRequest(pageUrl = pageUrl, navigationGeneration = generation), request)
        assertFalse(viewModel.uiState.value.showThoroughScan)

        // Calling requestThoroughScan again while showThoroughScan is false does not alter the request.
        viewModel.requestThoroughScan()
        assertEquals(request, viewModel.uiState.value.thoroughScanRequest)

        // A mismatched completion leaves the active request intact.
        viewModel.completeThoroughScanRequest(ThoroughScanRequest(pageUrl = pageUrl, navigationGeneration = generation + 1))
        assertEquals(request, viewModel.uiState.value.thoroughScanRequest)

        // The matching completion clears it once.
        viewModel.completeThoroughScanRequest(request!!)
        assertNull(viewModel.uiState.value.thoroughScanRequest)
    }

    @Test
    fun `thorough scan offer is suppressed when media is detected or navigation changes before delay elapses`() {
        val dispatcher = StandardTestDispatcher()
        setMainDispatcher(dispatcher)
        val viewModel = newViewModel()

        // Case 1: media detected before 1500ms.
        val page1 = "https://site.example/one"
        val gen1 = viewModel.onPageStarted(page1)
        viewModel.onPageFinished(page1, "One", gen1)
        dispatcher.scheduler.advanceTimeBy(500L)
        viewModel.onMediaDetected(
            DetectedMedia(
                url = "https://cdn.example/video.mp4",
                pageUrl = page1,
                mimeType = "video/mp4",
                source = DetectionSource.DOM,
            ),
            gen1,
        )
        dispatcher.scheduler.advanceTimeBy(1_500L)
        dispatcher.scheduler.runCurrent()
        assertFalse(viewModel.uiState.value.showThoroughScan)

        // Case 2: navigation invalidated before 1500ms.
        val page2 = "https://site.example/two"
        val gen2 = viewModel.onPageStarted(page2)
        viewModel.onPageFinished(page2, "Two", gen2)
        dispatcher.scheduler.advanceTimeBy(500L)
        viewModel.onNavigationInvalidated()
        dispatcher.scheduler.advanceTimeBy(1_500L)
        dispatcher.scheduler.runCurrent()
        assertFalse(viewModel.uiState.value.showThoroughScan)

        // Case 3: goHome before 1500ms.
        val page3 = "https://site.example/three"
        val gen3 = viewModel.onPageStarted(page3)
        viewModel.onPageFinished(page3, "Three", gen3)
        dispatcher.scheduler.advanceTimeBy(500L)
        viewModel.goHome()
        dispatcher.scheduler.advanceTimeBy(1_500L)
        dispatcher.scheduler.runCurrent()
        assertFalse(viewModel.uiState.value.showThoroughScan)
    }

    private suspend fun assertNavigationCancelsInFlightHead(navigate: (BrowserViewModel) -> Unit) {
        setMainDispatcher(UnconfinedTestDispatcher())
        val cancellationObserved = CompletableDeferred<Boolean>()
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .eventListener(object : EventListener() {
                override fun callFailed(call: Call, ioe: IOException) {
                    cancellationObserved.complete(call.isCanceled())
                }
            })
            .build()

        try {
            val viewModel = newViewModel(
                userAgent = "ChayaTestAgent/1.0",
                cookies = { "session=in-flight" },
                client = client,
            )
            val pageUrl = server.url("/watch").toString()
            val mediaUrl = server.url("/xhr/slow").toString()
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

            val generation = viewModel.onPageStarted(pageUrl)
            val verificationJob = viewModel.launchVerification(
                candidate = DetectedMedia(
                    url = mediaUrl,
                    pageUrl = pageUrl,
                    mimeType = null,
                    source = DetectionSource.XHR_FETCH,
                ),
                navigationGeneration = generation,
            )

            assertNotNull("HEAD request never reached MockWebServer", server.takeRequest(5, TimeUnit.SECONDS))
            navigate(viewModel)

            assertTrue(
                "navigation must cancel the in-flight OkHttp HEAD call",
                withTimeout(5_000) { cancellationObserved.await() },
            )
            awaitVerificationJob(verificationJob)
            assertTrue(viewModel.uiState.value.detectedMedia.isEmpty())
        } finally {
            client.dispatcher.executorService.shutdown()
            client.dispatcher.executorService.awaitTermination(5, TimeUnit.SECONDS)
            client.connectionPool.evictAll()
        }
    }

    private fun setMainDispatcher(dispatcher: TestDispatcher) {
        testDispatcher = dispatcher
        Dispatchers.setMain(dispatcher)
    }

    private fun BrowserViewModel.launchVerification(
        candidate: DetectedMedia,
        navigationGeneration: Long,
    ): Job? {
        val parentJob = viewModelScope.coroutineContext[Job]
        val existingJobs = parentJob?.children?.toSet().orEmpty()
        verifyMediaCandidate(candidate = candidate, navigationGeneration = navigationGeneration)
        return parentJob?.children?.firstOrNull { it !in existingJobs }
    }

    private suspend fun awaitVerificationJob(job: Job?) {
        if (job != null) {
            withTimeout(5_000) { job.join() }
        }
    }

    private fun newViewModel(
        userAgent: String? = "ChayaTestAgent/1.0",
        cookies: (String) -> String? = { null },
        client: OkHttpClient? = null,
    ): BrowserViewModel {
        val store = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                BrowserViewModel(RuntimeEnvironment.getApplication()) as T
        }
        val viewModel = ViewModelProvider(store, factory)[BrowserViewModel::class.java].apply {
            userAgentProvider = { userAgent }
            cookieProvider = cookies
            contentTypeClient = client
        }
        viewModelStores += store
        viewModels += viewModel
        return viewModel
    }
}
