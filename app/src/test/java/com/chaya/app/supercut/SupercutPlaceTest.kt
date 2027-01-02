package com.chaya.app.supercut

import android.os.Looper
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import com.chaya.app.ChayaApplication
import com.chaya.app.subtitles.LineSearch
import com.chaya.app.ui.theme.ChayaTheme
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Coming back from a full video opened from the reel carries on at the moment it was opened from. */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SupercutPlaceTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication() as ChayaApplication

    @After
    fun tearDown() = SupercutToOpen.clear()

    private fun saved(name: String): Long {
        val file = File(app.cacheDir, "supercut-place-$name").apply { writeBytes(ByteArray(32)) }
        return runBlocking {
            app.downloadManager.addOwnVideo(
                uri = file.toURI().toString(),
                name = name,
                mimeType = "video/mp4",
                sizeBytes = file.length(),
            )
        }
    }

    private fun said(id: Long, title: String) =
        LineSearch.Hit(id = id, title = title, language = "en", start = 1_000L, end = 3_000L, text = "actually yes", marks = listOf(0..7))

    @Test
    fun `the reel starts again at the moment a full video was opened from`() {
        val hits = listOf(said(saved("first.mp4"), "First"), said(saved("second.mp4"), "Second"))
        SupercutToOpen.open(LineSearch.Results(hits = hits, total = 2))
        val listeners = mutableListOf<Player.Listener>()
        val player = mockk<ExoPlayer>(relaxed = true)
        every { player.addListener(any()) } answers { listeners += firstArg<Player.Listener>() }
        every { player.applicationLooper } returns Looper.getMainLooper()
        every { player.mediaItemCount } returns 2
        every { player.currentMediaItemIndex } returns 1

        var reelShown by mutableStateOf(true)
        composeRule.setContent {
            ChayaTheme(darkTheme = true, reducedMotion = true) {
                if (reelShown) SupercutScreen(onClose = {}, onOpenVideo = { _, _ -> }, playerFor = { player })
            }
        }
        composeRule.waitUntil(10_000) { composeRule.onAllNodesWithText("1 of 2").fetchSemanticsNodes().isNotEmpty() }
        verify(exactly = 1) { player.setMediaSources(any<List<MediaSource>>(), 0, 0L) }

        // It plays on to the second moment, a tap opens that video in full, and the person comes back
        composeRule.runOnIdle {
            listeners.toList().forEach { it.onMediaItemTransition(null, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) }
        }
        reelShown = false
        composeRule.waitForIdle()
        reelShown = true

        composeRule.waitUntil(10_000) { composeRule.onAllNodesWithText("2 of 2").fetchSemanticsNodes().isNotEmpty() }
        verify(exactly = 1) { player.setMediaSources(any<List<MediaSource>>(), 1, 0L) }
    }

    @Test
    fun `another search starts its reel at the first moment`() {
        val results = LineSearch.Results(hits = listOf(said(1L, "First")), total = 1)
        SupercutToOpen.open(results)
        SupercutToOpen.consume(results)
        SupercutToOpen.place = 4
        assertEquals(4, SupercutToOpen.place)

        SupercutToOpen.open(results)
        assertEquals(0, SupercutToOpen.place)
    }
}
