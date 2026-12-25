package com.chaya.app

import android.content.Intent
import android.os.Bundle
import com.chaya.app.history.PagesToOpen
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MainActivityTest {

    private val controllers = mutableListOf<ActivityController<MainActivity>>()

    @After
    fun tearDown() {
        controllers.forEach { runCatching { it.destroy() } }
        controllers.clear()
        SharedLinks.pending.value?.let(SharedLinks::consume)
        OpenedDownloads.pending.value?.let(OpenedDownloads::consume)
        PagesToOpen.pending.value?.let(PagesToOpen::consume)
    }

    private fun buildActivity(intent: Intent? = null): ActivityController<MainActivity> =
        Robolectric.buildActivity(MainActivity::class.java, intent).also { controllers += it }

    @Test
    fun `onCreate with null savedInstanceState extracts text share intents`() {
        val plainShare = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "Check this https://example.com/video")
        }
        buildActivity(plainShare).create()
        assertEquals("Check this https://example.com/video", SharedLinks.pending.value)

        SharedLinks.consume("Check this https://example.com/video")

        val htmlShare = Intent(Intent.ACTION_SEND).apply {
            type = "text/html"
            putExtra(Intent.EXTRA_TEXT, "https://example.com/post")
        }
        buildActivity(htmlShare).create()
        assertEquals("https://example.com/post", SharedLinks.pending.value)
    }

    @Test
    fun `onCreate with null savedInstanceState ignores non-text and blank share intents`() {
        val imageShare = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_TEXT, "https://example.com/ignored")
        }
        buildActivity(imageShare).create()
        assertNull(SharedLinks.pending.value)

        val missingTypeShare = Intent(Intent.ACTION_SEND).apply {
            putExtra(Intent.EXTRA_TEXT, "https://example.com/no-type")
        }
        buildActivity(missingTypeShare).create()
        assertNull(SharedLinks.pending.value)

        val blankTextShare = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "   ")
        }
        buildActivity(blankTextShare).create()
        assertNull(SharedLinks.pending.value)

        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "https://example.com/view")
        }
        buildActivity(viewIntent).create()
        assertNull(SharedLinks.pending.value)
    }

    @Test
    fun `onCreate with null savedInstanceState extracts valid download ids and ignores negative ones`() {
        val validDownload = Intent(Intent.ACTION_MAIN).apply {
            putExtra(OpenedDownloads.EXTRA_DOWNLOAD_ID, 42L)
        }
        buildActivity(validDownload).create()
        assertEquals(42L, OpenedDownloads.pending.value)

        OpenedDownloads.consume(42L)

        val zeroDownload = Intent(Intent.ACTION_MAIN).apply {
            putExtra(OpenedDownloads.EXTRA_DOWNLOAD_ID, 0L)
        }
        buildActivity(zeroDownload).create()
        assertEquals(0L, OpenedDownloads.pending.value)

        OpenedDownloads.consume(0L)

        val negativeDownload = Intent(Intent.ACTION_MAIN).apply {
            putExtra(OpenedDownloads.EXTRA_DOWNLOAD_ID, -1L)
        }
        buildActivity(negativeDownload).create()
        assertNull(OpenedDownloads.pending.value)
    }

    @Test
    fun `onCreate with non-null savedInstanceState skips extracting share and download extras`() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "https://example.com/rotated")
            putExtra(OpenedDownloads.EXTRA_DOWNLOAD_ID, 77L)
        }
        val savedState = Bundle().apply { putString("restored", "yes") }

        buildActivity(intent).create(savedState)

        assertNull(SharedLinks.pending.value)
        assertNull(OpenedDownloads.pending.value)
    }

    @Test
    fun `onNewIntent updates activity intent and extracts share and download extras`() {
        val controller = buildActivity(Intent(Intent.ACTION_MAIN)).create()
        val activity = controller.get()

        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "https://example.com/warm-share")
        }
        controller.newIntent(shareIntent)
        assertSame(shareIntent, activity.intent)
        assertEquals("https://example.com/warm-share", SharedLinks.pending.value)

        val downloadIntent = Intent(Intent.ACTION_MAIN).apply {
            putExtra(OpenedDownloads.EXTRA_DOWNLOAD_ID, 123L)
        }
        controller.newIntent(downloadIntent)
        assertSame(downloadIntent, activity.intent)
        assertEquals(123L, OpenedDownloads.pending.value)

        // Invalid extras on a subsequent onNewIntent do not overwrite pending values.
        val invalidIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_TEXT, "https://example.com/ignored")
            putExtra(OpenedDownloads.EXTRA_DOWNLOAD_ID, -5L)
        }
        controller.newIntent(invalidIntent)
        assertSame(invalidIntent, activity.intent)
        assertEquals("https://example.com/warm-share", SharedLinks.pending.value)
        assertEquals(123L, OpenedDownloads.pending.value)
    }
}
