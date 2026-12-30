package com.chaya.app.update

import android.content.Intent
import android.os.Bundle
import com.chaya.app.ChayaApplication
import com.chaya.app.MainActivity
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppUpdateStartupTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private val controllers = mutableListOf<ActivityController<MainActivity>>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        controllers.forEach { runCatching { it.destroy() } }
        controllers.clear()
        val app = RuntimeEnvironment.getApplication() as ChayaApplication
        app.resetAppUpdateForTests()
        server.shutdown()
    }

    private fun releaseJson(tag: String): String = """
        {
          "tag_name": "$tag",
          "html_url": "https://github.com/katariyaVivek/chaya/releases/tag/$tag",
          "draft": false,
          "prerelease": false
        }
    """.trimIndent()

    @Test
    fun `cached update shows before any network check`() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as ChayaApplication
        val cacheFile = File(tempFolder.root, "app_update.json")
        val now = 1_700_000_000_000L
        AppUpdateCache(cacheFile).write(
            AppUpdateCache.Entry(
                checkedAtMillis = now,
                etag = "\"v070\"",
                latestVersion = "0.7.0",
                releaseUrl = "https://github.com/katariyaVivek/chaya/releases/tag/v0.7.0",
            ),
        )
        val checker = AppUpdateChecker(
            installedVersion = "0.6.0",
            cacheFile = cacheFile,
            releaseUrl = server.url("/repos/katariyaVivek/chaya/releases/latest"),
            clock = { now },
            requireHttps = false,
        )

        app.resetAppUpdateForTests(checker = checker, delayMillis = 0L)
        app.loadCachedAppUpdateState().join()

        assertEquals(
            AppUpdateState.Available(
                version = "0.7.0",
                releaseUrl = "https://github.com/katariyaVivek/chaya/releases/tag/v0.7.0",
            ),
            app.appUpdateState.value,
        )
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `cached update stays when a due network check fails`() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as ChayaApplication
        val cacheFile = File(tempFolder.root, "app_update.json")
        val yesterday = 1_700_000_000_000L
        val now = yesterday + AppUpdateChecker.CHECK_INTERVAL_MILLIS + 1_000L
        AppUpdateCache(cacheFile).write(
            AppUpdateCache.Entry(
                checkedAtMillis = yesterday,
                etag = "\"v070\"",
                latestVersion = "0.7.0",
                releaseUrl = "https://github.com/katariyaVivek/chaya/releases/tag/v0.7.0",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(500).setBody("server error"))
        val checker = AppUpdateChecker(
            installedVersion = "0.6.0",
            cacheFile = cacheFile,
            releaseUrl = server.url("/repos/katariyaVivek/chaya/releases/latest"),
            clock = { now },
            requireHttps = false,
        )

        app.resetAppUpdateForTests(checker = checker, delayMillis = 0L)
        app.loadCachedAppUpdateState().join()
        assertEquals(
            AppUpdateState.Available(
                version = "0.7.0",
                releaseUrl = "https://github.com/katariyaVivek/chaya/releases/tag/v0.7.0",
            ),
            app.appUpdateState.value,
        )

        app.checkAppUpdateSoon()
        app.appUpdateCheckJob?.join()

        assertEquals(1, server.requestCount)
        assertEquals(
            AppUpdateState.Available(
                version = "0.7.0",
                releaseUrl = "https://github.com/katariyaVivek/chaya/releases/tag/v0.7.0",
            ),
            app.appUpdateState.value,
        )
    }

    @Test
    fun `cached update goes away after upgrading Chaya`() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as ChayaApplication
        val cacheFile = File(tempFolder.root, "app_update.json")
        val now = 1_700_000_000_000L
        AppUpdateCache(cacheFile).write(
            AppUpdateCache.Entry(
                checkedAtMillis = now,
                etag = "\"v070\"",
                latestVersion = "0.7.0",
                releaseUrl = "https://github.com/katariyaVivek/chaya/releases/tag/v0.7.0",
            ),
        )
        val upgradedChecker = AppUpdateChecker(
            installedVersion = "0.7.0",
            cacheFile = cacheFile,
            releaseUrl = server.url("/repos/katariyaVivek/chaya/releases/latest"),
            clock = { now },
            requireHttps = false,
        )

        app.resetAppUpdateForTests(checker = upgradedChecker, delayMillis = 0L)
        app.loadCachedAppUpdateState().join()

        assertEquals(AppUpdateState.UpToDate, app.appUpdateState.value)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `MainActivity runs the update check once per run of the app and not again after rotation`() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as ChayaApplication
        val cacheFile = File(tempFolder.root, "app_update.json")
        val now = 1_700_000_000_000L
        server.enqueue(MockResponse().setResponseCode(200).setBody(releaseJson("v0.7.0")))
        server.enqueue(MockResponse().setResponseCode(200).setBody(releaseJson("v0.8.0")))
        val checker = AppUpdateChecker(
            installedVersion = "0.6.0",
            cacheFile = cacheFile,
            releaseUrl = server.url("/repos/katariyaVivek/chaya/releases/latest"),
            clock = { now },
            requireHttps = false,
        )

        app.resetAppUpdateForTests(checker = checker, delayMillis = 0L)

        // First launch starts the check once against MockWebServer.
        val first = Robolectric.buildActivity(MainActivity::class.java, Intent(Intent.ACTION_MAIN))
            .also { controllers += it }
        first.create()
        app.appUpdateCheckJob?.join()

        assertEquals(1, server.requestCount)
        assertEquals(
            AppUpdateState.Available(
                version = "0.7.0",
                releaseUrl = "https://github.com/katariyaVivek/chaya/releases/tag/v0.7.0",
            ),
            app.appUpdateState.value,
        )

        // Rotation / recreation in the same app run must not trigger a second check.
        val rotated = Robolectric.buildActivity(MainActivity::class.java, Intent(Intent.ACTION_MAIN))
            .also { controllers += it }
        rotated.create(Bundle().apply { putString("rotated", "true") })
        app.appUpdateCheckJob?.join()

        assertEquals(1, server.requestCount)
    }
}
