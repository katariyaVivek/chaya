package com.chaya.app.ui.components

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import coil3.ImageLoader
import coil3.request.ErrorResult
import coil3.request.NullRequestDataException
import com.chaya.app.download.QualityCap
import com.chaya.app.filesearch.LocalSearchThumbnailImageLoader
import com.chaya.app.platform.LinkState
import com.chaya.app.platform.PlatformException
import com.chaya.app.platform.PlatformMatcher
import com.chaya.app.platform.PlaylistState
import com.chaya.app.platform.PlaylistVideo
import com.chaya.app.ui.theme.ChayaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w412dp-h915dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlaylistSheetTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val playlistMatch = PlatformMatcher.matchPlaylist("https://www.youtube.com/playlist?list=PLdesign123")!!
    private val sampleVideos = listOf(
        PlaylistVideo("v1", "Building a Minimalist Workstation in 2026", 862L),
        PlaylistVideo("v2", "The Art of Quiet Interfaces & Typography", 525L),
        PlaylistVideo("v3", "Analog Synthesizers for Beginners — Part 1", 1330L),
    )

    @Test
    fun `Ready state shows streaming selection, Select all, Clear, quality chips, subtitles, and Save N videos`() {
        var savedVideos: List<PlaylistVideo>? = null
        var savedQuality: QualityCap? = null
        var savedSubtitles: Boolean? = null

        composeRule.setContent {
            ChayaTheme(darkTheme = false) {
                PlaylistSheetContent(
                    state = PlaylistState.Ready(
                        match = playlistMatch,
                        title = "Design Systems & Calm Tech",
                        videos = sampleVideos,
                    ),
                    onSave = { videos, quality, subtitles ->
                        savedVideos = videos
                        savedQuality = quality
                        savedSubtitles = subtitles
                    },
                    onRetry = {},
                )
            }
        }

        composeRule.onNodeWithText("Design Systems & Calm Tech").assertIsDisplayed()
        composeRule.onNodeWithText("YouTube · 3 videos").assertIsDisplayed()
        composeRule.onNodeWithText("3 chosen").assertIsDisplayed()
        composeRule.onNodeWithText("Save 3 videos").assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithText("Up to 1080p · saved one by one").assertIsDisplayed()

        // Deselect one video -> 2 chosen.
        composeRule.onNodeWithText("The Art of Quiet Interfaces & Typography").performClick()
        composeRule.onNodeWithText("2 chosen").assertIsDisplayed()
        composeRule.onNodeWithText("Save 2 videos").assertIsDisplayed()

        // Clear disables primary button.
        composeRule.onNodeWithText("Clear").performClick()
        composeRule.onNodeWithText("0 chosen").assertIsDisplayed()
        composeRule.onNodeWithText("Select videos to save").assertIsNotEnabled()

        // Select all restores all 3.
        composeRule.onNodeWithText("Select all").performClick()
        composeRule.onNodeWithText("3 chosen").assertIsDisplayed()

        // Choosing Audio only hides Make subtitles; switching back to Up to 720p shows it again.
        composeRule.onNodeWithText("Audio only").performClick()
        composeRule.onNodeWithText("Make subtitles").assertDoesNotExist()
        composeRule.onNodeWithText("Up to 720p").performClick()
        composeRule.onNodeWithText("Make subtitles").assertIsDisplayed().performClick()

        composeRule.onNodeWithText("Save 3 videos").performClick()
        assertEquals(3, savedVideos?.size)
        assertEquals(QualityCap.UP_TO_720P, savedQuality)
        assertEquals(true, savedSubtitles)
    }

    @Test
    fun `Listing state shows videos streaming in and progress footer`() {
        composeRule.setContent {
            ChayaTheme(darkTheme = false) {
                PlaylistSheetContent(
                    state = PlaylistState.Listing(
                        match = playlistMatch,
                        title = null,
                        videos = sampleVideos.take(2),
                    ),
                    onSave = { _, _, _ -> },
                    onRetry = {},
                )
            }
        }

        composeRule.onNodeWithText("YouTube playlist").assertIsDisplayed()
        composeRule.onNodeWithText("YouTube · 2 videos · finding more…").assertIsDisplayed()
        composeRule.onNodeWithText("Finding more videos…").assertIsDisplayed()
        composeRule.onNodeWithText("Save 2 videos").assertIsDisplayed().assertIsEnabled()
    }

    @Test
    fun `Failed state shows plain reason, Try again, Open webpage, and never offers sign-in`() {
        var retried = false
        composeRule.setContent {
            ChayaTheme(darkTheme = false) {
                PlaylistSheetContent(
                    state = PlaylistState.Failed(
                        match = playlistMatch,
                        problem = PlatformException(PlatformException.Kind.PRIVATE),
                    ),
                    onSave = { _, _, _ -> },
                    onRetry = { retried = true },
                )
            }
        }

        composeRule.onNodeWithText("Couldn't list this playlist").assertIsDisplayed()
        composeRule.onNodeWithText("This video is private.").assertIsDisplayed()
        composeRule.onNodeWithText("Use my sign-in").assertDoesNotExist()
        composeRule.onNodeWithText("Try again").performClick()
        assertTrue(retried)
    }

    @Test
    fun `PlatformSheet shows View whole playlist for watch with list links`() {
        val watchUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PLwatch123"
        val singleMatch = PlatformMatcher.match(watchUrl)!!
        val watchPlaylist = PlatformMatcher.matchPlaylist(watchUrl)!!
        var openedPlaylist: String? = null

        composeRule.setContent {
            ChayaTheme(darkTheme = false) {
                PlatformSheet(
                    state = LinkState.Looking(singleMatch),
                    onDismiss = {},
                    onRetry = {},
                    onRetryWithSignIn = {},
                    watchPlaylist = watchPlaylist,
                    onOpenPlaylist = { openedPlaylist = it.url },
                )
            }
        }

        composeRule.onNodeWithText("View whole playlist").assertIsDisplayed().performClick()
        assertEquals(watchPlaylist.url, openedPlaylist)
    }

    @Test
    fun `Ready PlaylistSheetContent renders cleanly in light theme`() {
        var rootView: android.view.View? = null
        composeRule.setContent {
            ChayaTheme(darkTheme = false) {
                rootView = LocalView.current
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceContainerLow),
                ) {
                    PlaylistSheetContent(
                        state = PlaylistState.Ready(
                            match = playlistMatch,
                            title = "Design Systems & Calm Tech",
                            videos = sampleVideos,
                        ),
                        onSave = { _, _, _ -> },
                        onRetry = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Design Systems & Calm Tech").assertIsDisplayed()
        composeRule.onNodeWithText("Save 3 videos").assertIsDisplayed()
        val outPath = System.getProperty("chaya.playlistScreenshotPath")
        val view = rootView
        if (outPath != null && view != null && view.width > 0 && view.height > 0) {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val outFile = File(outPath)
            FileOutputStream(outFile).use { stream ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
            }
            assertTrue(outFile.length() > 0L)
        }
    }

    @Test
    fun `PlaylistVideoRow routes HTTPS thumbnails through LocalSearchThumbnailImageLoader and ignores HTTP`() {
        val app = RuntimeEnvironment.getApplication()
        val seenModels = mutableListOf<Any?>()
        val spyLoader = ImageLoader.Builder(app)
            .components {
                add(
                    coil3.intercept.Interceptor { chain ->
                        seenModels += chain.request.data
                        ErrorResult(null, chain.request, NullRequestDataException())
                    },
                )
            }
            .build()

        val videos = listOf(
            PlaylistVideo(
                id = "v1",
                title = "Secure Thumb Video",
                durationSeconds = 120L,
                thumbnailUrl = "https://cdn.example/poster.jpg",
            ),
            PlaylistVideo(
                id = "v2",
                title = "Cleartext Thumb Video",
                durationSeconds = 180L,
                thumbnailUrl = "http://cdn.example/insecure.jpg",
            ),
        )

        composeRule.setContent {
            CompositionLocalProvider(LocalSearchThumbnailImageLoader provides spyLoader) {
                ChayaTheme(darkTheme = false) {
                    PlaylistSheetContent(
                        state = PlaylistState.Ready(
                            match = playlistMatch,
                            title = "Thumbnail Hardening",
                            videos = videos,
                        ),
                        onSave = { _, _, _ -> },
                        onRetry = {},
                    )
                }
            }
        }

        composeRule.waitUntil(5_000) { "https://cdn.example/poster.jpg" in seenModels }
        assertTrue(seenModels.contains("https://cdn.example/poster.jpg"))
        assertFalse(
            "Non-HTTPS thumbnail URL must not be handed to Coil",
            seenModels.contains("http://cdn.example/insecure.jpg"),
        )
        composeRule.onNodeWithText("Secure Thumb Video").assertIsDisplayed()
        composeRule.onNodeWithText("Cleartext Thumb Video").assertIsDisplayed()
    }
}
