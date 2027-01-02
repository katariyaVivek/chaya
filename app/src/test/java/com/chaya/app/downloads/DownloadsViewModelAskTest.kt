package com.chaya.app.downloads

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.chaya.app.ChayaApplication
import com.chaya.app.ai.AiService
import com.chaya.app.ai.AiSettings
import com.chaya.app.ask.SpokenMoment
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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

/**
 * Tests [DownloadsViewModel.askMoments] and [DownloadsViewModel.answerQuestion] against real
 * subtitle files and [MockWebServer] through [ChayaApplication.aiKeys] and [ChayaApplication.aiClient].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadsViewModelAskTest {

    private val app: ChayaApplication
        get() = RuntimeEnvironment.getApplication() as ChayaApplication

    private val subtitlesDir: File
        get() = File(app.filesDir, "subtitles")

    @Before
    fun setUp() {
        subtitlesDir.deleteRecursively()
        subtitlesDir.mkdirs()
        app.aiKeys.settings = AiSettings()
    }

    @After
    fun tearDown() {
        subtitlesDir.deleteRecursively()
        app.aiKeys.settings = AiSettings()
    }

    private fun createViewModel(): Pair<DownloadsViewModel, ViewModelStore> {
        val store = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                DownloadsViewModel(application = app) as T
        }
        return ViewModelProvider(store, factory)[DownloadsViewModel::class.java] to store
    }

    @Test
    fun `askMoments indexes subtitles under filesDir and respects among filter`() = runBlocking {
        File(subtitlesDir, "11.en.srt").writeText(
            """
            1
            00:00:05,000 --> 00:00:12,000
            Let us prepare the workspace before we start.

            2
            00:00:13,000 --> 00:00:22,000
            Always flush brake fluid every two years so moisture does not boil on long descents.
            """.trimIndent(),
        )
        val task = DownloadTask(
            id = 11L,
            url = "https://cdn.example/11",
            pageUrl = "https://www.youtube.com/watch?v=11",
            fileName = "Brake Bleed.mp4",
            mimeType = "video/mp4",
            state = DownloadState.COMPLETED,
            title = "Brake Bleed",
        )
        val (vm, store) = createViewModel()
        try {
            val found = vm.askMoments(
                query = "why should you flush brake fluid every two years",
                videos = listOf(task),
                among = setOf(11L),
            )
            assertEquals(1, found.size)
            assertEquals(11L, found.first().videoId)
            assertTrue(found.first().excerpt.contains("moisture", ignoreCase = true))

            val filteredOut = vm.askMoments(
                query = "why should you flush brake fluid every two years",
                videos = listOf(task),
                among = setOf(99L),
            )
            assertTrue(filteredOut.isEmpty())
        } finally {
            store.clear()
        }
    }

    @Test
    fun `answerQuestion returns null when unconfigured and grounded answer when configured`() = runBlocking {
        val moments = listOf(
            SpokenMoment(
                rank = 1,
                videoId = 11L,
                videoTitle = "Brake Bleed",
                language = "en",
                windowStartMs = 5_000L,
                windowEndMs = 30_000L,
                answerStartMs = 13_000L,
                playAtMs = 11_000L,
                excerpt = "Always flush brake fluid every two years so moisture does not boil on long descents.",
                passageText = "Always flush brake fluid every two years so moisture does not boil on long descents.",
                score = 4.2,
            ),
        )
        val (vm, store) = createViewModel()
        try {
            // Unconfigured (offline / no API key)
            assertNull(vm.answerQuestion("why flush brake fluid", moments))
            assertNull(vm.answerService())

            // Configured with local MockWebServer
            val server = MockWebServer()
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "choices": [
                            {
                              "message": {
                                "content": "Flushing brake fluid prevents absorbed moisture from boiling on long descents [1]. Uncited sentence."
                              }
                            }
                          ]
                        }
                        """.trimIndent(),
                    ),
            )
            server.start()
            try {
                app.aiKeys.settings = AiSettings(
                    service = AiService.CUSTOM,
                    address = server.url("/v1").toString().trimEnd('/'),
                    model = "local-test",
                )

                assertEquals("the service you set up", vm.answerService())
                val answer = vm.answerQuestion("why flush brake fluid", moments)
                assertNotNull(answer)
                assertEquals(1, answer!!.sentences.size)
                assertEquals(listOf(1), answer.sentences.first().citations)
                assertTrue(answer.sentences.first().text.contains("moisture"))
            } finally {
                server.shutdown()
            }
        } finally {
            store.clear()
        }
    }
}
