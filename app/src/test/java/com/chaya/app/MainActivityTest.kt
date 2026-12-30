package com.chaya.app

import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import com.chaya.app.history.PagesToOpen
import com.chaya.app.ui.player.PipAspectRatio
import com.chaya.app.ui.player.PipConfig
import com.chaya.app.update.AppUpdateCache
import com.chaya.app.update.AppUpdateChecker
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MainActivityTest {

    private val controllers = mutableListOf<ActivityController<MainActivity>>()

    @Before
    fun setUp() {
        // Keep MainActivity tests completely offline so checkAppUpdateSoon() can never reach api.github.com.
        val app = RuntimeEnvironment.getApplication() as ChayaApplication
        val now = System.currentTimeMillis()
        val cacheFile = File(app.cacheDir, "test_app_update_fresh.json")
        AppUpdateCache(cacheFile).write(
            AppUpdateCache.Entry(
                checkedAtMillis = now,
                etag = null,
                latestVersion = null,
                releaseUrl = null,
            ),
        )
        app.resetAppUpdateForTests(
            checker = AppUpdateChecker(
                installedVersion = BuildConfig.VERSION_NAME,
                cacheFile = cacheFile,
                releaseUrl = "http://127.0.0.1:1/never-called".toHttpUrl(),
                clock = { now },
                requireHttps = false,
            ),
            delayMillis = 0L,
        )
    }

    @After
    fun tearDown() {
        controllers.forEach { runCatching { it.destroy() } }
        controllers.clear()
        (RuntimeEnvironment.getApplication() as ChayaApplication).resetAppUpdateForTests()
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

    @Test
    fun `manifest declares MainActivity with supportsPictureInPicture`() {
        val manifest = java.io.File("src/main/AndroidManifest.xml").readText()
        val activityBlock = Regex("""<activity\b[^>]*android:name="\.MainActivity"[^>]*>""").find(manifest)?.value
        assertTrue("MainActivity entry not found in AndroidManifest.xml", activityBlock != null)
        assertTrue(
            "MainActivity must declare android:supportsPictureInPicture=\"true\"",
            activityBlock!!.contains("""android:supportsPictureInPicture="true""""),
        )
        assertTrue(
            "MainActivity must keep configChanges for seamless PiP transitions",
            activityBlock.contains("screenSize") &&
                activityBlock.contains("smallestScreenSize") &&
                activityBlock.contains("screenLayout") &&
                activityBlock.contains("orientation"),
        )
    }

    @Test
    @Config(sdk = [28])
    fun `onUserLeaveHint enters PiP on Android 8-11 only when eligible on player`() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE, true)

        val controller = buildActivity(Intent(Intent.ACTION_MAIN)).create().start().resume()
        val activity = controller.get()

        // Not on player / ineligible: leaving does not enter PiP
        activity.pipHost.updateConfig(PipConfig.Disabled)
        controller.userLeaving()
        assertFalse(activity.isInPictureInPictureMode)

        // Actively playing video on player: leaving enters PiP on API 28
        activity.pipHost.updateConfig(
            PipConfig(
                autoEnterEligible = true,
                canEnterManually = true,
                aspectRatio = PipAspectRatio.of(1920, 1080),
            ),
        )
        controller.userLeaving()
        assertTrue(activity.isInPictureInPictureMode)
    }

    @Test
    fun `onUserLeaveHint does not manually enter PiP on Android 12+ where auto-enter applies`() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE, true)

        val controller = buildActivity(Intent(Intent.ACTION_MAIN)).create().start().resume()
        val activity = controller.get()
        activity.pipHost.updateConfig(
            PipConfig(
                autoEnterEligible = true,
                canEnterManually = true,
                aspectRatio = PipAspectRatio.of(1920, 1080),
            ),
        )

        controller.userLeaving()
        assertFalse(activity.isInPictureInPictureMode)
    }

    @Test
    fun `onPictureInPictureModeChanged invokes dismiss callback only when closed at CREATED, not when expanded`() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE, true)

        val controller = buildActivity(Intent(Intent.ACTION_MAIN)).create().start().resume()
        val activity = controller.get()
        var dismissed = 0
        val unregister = activity.pipHost.setOnDismissed { dismissed++ }
        try {
            // Enter PiP
            activity.onPictureInPictureModeChanged(true, Configuration())
            assertTrue(activity.pipHost.inPictureInPictureMode.value)
            assertEquals(0, dismissed)

            // Expand back to full player (activity is still STARTED/RESUMED) -> must not pause/dismiss
            activity.onPictureInPictureModeChanged(false, Configuration())
            assertFalse(activity.pipHost.inPictureInPictureMode.value)
            assertEquals(0, dismissed)

            // Enter PiP again, then close the floating window (onStop -> CREATED before callback)
            activity.onPictureInPictureModeChanged(true, Configuration())
            controller.pause().stop()
            activity.onPictureInPictureModeChanged(false, Configuration())
            assertFalse(activity.pipHost.inPictureInPictureMode.value)
            assertEquals(1, dismissed)
        } finally {
            unregister()
        }
    }
}
