package com.chaya.app.library

import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.downloads.DownloadActions
import com.chaya.app.downloads.DownloadsContent
import com.chaya.app.home.HomeContent
import com.chaya.app.ui.player.PlayerFailureOverlay
import com.chaya.app.ui.theme.ChayaTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.nio.file.Files
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h891dp")
class CarefulOpenerTest {
    @get:Rule
    val compose = createComposeRule()

    private var opened = 0

    private fun tapOn(name: String, darkTheme: Boolean = false) {
        compose.setContent {
            ChayaTheme(darkTheme = darkTheme) {
                val open = rememberCarefulOpener()
                TextButton(onClick = { open(FileToOpen(name, null, null)) { opened++ } }) { Text("Tap") }
            }
        }
        compose.onNodeWithText("Tap").performClick()
    }

    private fun waitFor(text: String) = compose.waitUntil(5_000) {
        compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
    }

    private fun assertRiskSheet(risk: FileRisk, name: String) {
        waitFor(risk.title)
        compose.onNodeWithText(risk.title)
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))

        compose.onNodeWithText(risk.wordsFor(name)).assertIsDisplayed()

        val dontOpen = compose.onNodeWithText("Don't open")
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .assertWidthIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))

        val openAnyway = compose.onNodeWithText("Open anyway")
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .assertWidthIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))

        assertTrue(
            "Expected primary Don't open button to appear above Open anyway",
            dontOpen.getUnclippedBoundsInRoot().bottom <= openAnyway.getUnclippedBoundsInRoot().top,
        )
    }

    @Test
    fun `a document opens at once`() {
        tapOn("Report.pdf")
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            opened == 1
        }
    }

    @Test
    fun `a document opens on the main thread after off-thread risk check`() {
        var openedOnMainThread: Boolean? = null
        compose.setContent {
            ChayaTheme {
                val open = rememberCarefulOpener()
                TextButton(onClick = {
                    open(FileToOpen("Report.pdf", null, null)) {
                        openedOnMainThread = Looper.getMainLooper().isCurrentThread
                        opened++
                    }
                }) { Text("Tap") }
            }
        }
        compose.onNodeWithText("Tap").performClick()
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            opened == 1
        }
        assertEquals(true, openedOnMainThread)
    }

    @Test
    fun `a disguised app opens only when the person says so`() {
        tapOn("Film.mp4.apk")
        assertRiskSheet(FileRisk.DISGUISED, "Film.mp4.apk")
        assertEquals(0, opened)
        compose.onNodeWithText("Open anyway").performClick()
        compose.waitUntil(5_000) { opened == 1 }
    }

    @Test
    fun `an app the person leaves is not opened`() {
        tapOn("Setup.apk")
        assertRiskSheet(FileRisk.APP, "Setup.apk")
        compose.onNodeWithText("Don't open").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("This is an app").assertDoesNotExist()
        assertEquals(0, opened)
    }

    @Test
    fun `sheet shows heading semantics and 48dp buttons for APP in light theme and DISGUISED in dark theme`() {
        var openedCount = 0
        var dismissedCount = 0
        compose.setContent {
            ChayaTheme(darkTheme = false) {
                RiskExplained(
                    name = "Installer.apk",
                    risk = FileRisk.APP,
                    onOpen = { openedCount++ },
                    onDismiss = { dismissedCount++ },
                )
            }
        }
        assertRiskSheet(FileRisk.APP, "Installer.apk")
        compose.onNodeWithText("Don't open").performClick()
        assertEquals(0, openedCount)
        assertEquals(1, dismissedCount)

        compose.onNodeWithText("Open anyway").performClick()
        assertEquals(1, openedCount)
        assertEquals(1, dismissedCount)
    }

    @Test
    fun `sheet renders inside always-dark theme with heading semantics and 48dp buttons`() {
        tapOn("Film.mp4.apk", darkTheme = true)
        assertRiskSheet(FileRisk.DISGUISED, "Film.mp4.apk")
        compose.onNodeWithText("Don't open").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(FileRisk.DISGUISED.title).assertDoesNotExist()
        assertEquals(0, opened)
    }

    @Test
    fun `back dismisses RiskExplained sheet without invoking onOpen`() {
        var openedCount = 0
        var dismissedCount = 0
        compose.setContent {
            ChayaTheme {
                RiskExplained(
                    name = "Setup.apk",
                    risk = FileRisk.APP,
                    onOpen = { openedCount++ },
                    onDismiss = { dismissedCount++ },
                )
            }
        }
        compose.waitForIdle()

        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("Expected an active bottom sheet dialog window", dialog)
        @Suppress("DEPRECATION")
        dialog.onBackPressed()
        compose.waitForIdle()

        assertEquals(0, openedCount)
        assertEquals(1, dismissedCount)
    }

    @Test
    fun `back dismisses rememberCarefulOpener sheet and counts as Don't open`() {
        tapOn("Setup.apk")
        waitFor(FileRisk.APP.title)

        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("Expected an active bottom sheet dialog window", dialog)
        @Suppress("DEPRECATION")
        dialog.onBackPressed()
        compose.waitForIdle()

        compose.onNodeWithText(FileRisk.APP.title).assertDoesNotExist()
        assertEquals(0, opened)
    }

    @Test
    fun `Library entry point shows RiskExplained sheet before opening an app`() {
        val apkTask = DownloadTask(
            id = 1,
            url = "https://example.com/Setup.apk",
            pageUrl = "https://example.com",
            fileName = "Setup.apk",
            mimeType = "application/vnd.android.package-archive",
            filePath = "/tmp/Setup.apk",
            state = DownloadState.COMPLETED,
        )
        compose.setContent {
            ChayaTheme {
                val snackbar = remember { SnackbarHostState() }
                val openCarefully = rememberCarefulOpener()
                DownloadsContent(
                    onPlace = {},
                    tasks = listOf(apkTask),
                    grid = false,
                    onGridChange = {},
                    files = null,
                    snackbarHostState = snackbar,
                    actions = DownloadActions(
                        open = { task -> openCarefully(FileToOpen(task)) { opened++ } },
                    ),
                )
            }
        }

        compose.onNodeWithText("Setup.apk").performClick()
        assertRiskSheet(FileRisk.APP, "Setup.apk")
        assertEquals(0, opened)

        compose.onNodeWithText("Don't open").performClick()
        compose.waitForIdle()
        assertEquals(0, opened)

        compose.onNodeWithText("Setup.apk").performClick()
        waitFor(FileRisk.APP.title)
        compose.onNodeWithText("Open anyway").performClick()
        compose.waitUntil(5_000) { opened == 1 }
    }

    @Test
    fun `Home deck entry point shows RiskExplained sheet before opening an app`() {
        val now = System.currentTimeMillis()
        val apkTask = DownloadTask(
            id = 2,
            url = "https://example.com/Film.mp4.apk",
            pageUrl = "https://example.com",
            fileName = "Film.mp4.apk",
            title = "Film.mp4.apk",
            mimeType = "application/vnd.android.package-archive",
            filePath = "/tmp/Film.mp4.apk",
            state = DownloadState.COMPLETED,
            createdAt = now,
            updatedAt = now,
        )
        compose.setContent {
            ChayaTheme {
                Box(Modifier.fillMaxSize()) {
                    val openCarefully = rememberCarefulOpener()
                    HomeContent(
                        tasks = listOf(apkTask),
                        files = null,
                        onPlace = {},
                        actions = DownloadActions(
                            open = { task -> openCarefully(FileToOpen(task)) { opened++ } },
                        ),
                    )
                }
            }
        }

        compose.onNode(hasContentDescription("Film.mp4.apk", substring = true)).performClick()
        assertRiskSheet(FileRisk.DISGUISED, "Film.mp4.apk")
        assertEquals(0, opened)

        compose.onNodeWithText("Open anyway").performClick()
        compose.waitUntil(5_000) { opened == 1 }
    }

    @Test
    fun `PictureViewer entry point shows RiskExplained sheet before opening externally`() {
        val apkTask = DownloadTask(
            id = 3,
            url = "https://example.com/Setup.apk",
            pageUrl = "https://example.com",
            fileName = "Setup.apk",
            title = "Setup.apk",
            mimeType = "application/vnd.android.package-archive",
            filePath = "/tmp/Setup.apk",
            state = DownloadState.COMPLETED,
        )
        compose.setContent {
            ChayaTheme {
                val openCarefully = rememberCarefulOpener()
                PictureViewer(
                    pages = listOf(
                        ViewerPage(
                            key = "task:3",
                            title = "Setup.apk",
                            model = null,
                            isVideo = true,
                        ),
                    ),
                    start = 0,
                    onClose = {},
                    onShare = {},
                    onPlay = { openCarefully(FileToOpen(apkTask)) { opened++ } },
                )
            }
        }

        compose.onNodeWithContentDescription("Play Setup.apk").performClick()
        assertRiskSheet(FileRisk.APP, "Setup.apk")
        assertEquals(0, opened)

        compose.onNodeWithText("Open anyway").performClick()
        compose.waitUntil(5_000) { opened == 1 }
    }

    @Test
    fun `ZipViewerRoute entry point shows RiskExplained sheet before opening an app inside a ZIP`() {
        val dir = Files.createTempDirectory("chaya-zip-risk").toFile()
        try {
            val zipTask = DownloadTask(
                id = 4,
                url = "chaya-archive://example/bundle",
                pageUrl = "https://example.com/bundle",
                fileName = "bundle.zip",
                mimeType = "application/zip",
                filePath = File(dir, "bundle.zip").path,
                state = DownloadState.COMPLETED,
                title = "Bundle",
            )
            val entries = listOf(ZipItem("Clip.mp4.apk", "Clip.mp4.apk", 42, null))
            val files = object : LibraryFiles {
                override suspend fun frameFor(task: DownloadTask): File? = null
                override suspend fun zipItems(task: DownloadTask) = Result.success(entries)
                override suspend fun zipFile(task: DownloadTask, item: ZipItem) =
                    File(dir, item.name).apply { writeText("stub") }
                override fun forget(task: DownloadTask) = Unit
            }

            compose.setContent {
                ChayaTheme {
                    val openCarefully = rememberCarefulOpener()
                    ZipViewerRoute(
                        taskId = zipTask.id,
                        tasks = listOf(zipTask),
                        files = files,
                        onClose = {},
                        onOpenPicture = { _, _ -> },
                        onOpenFile = { name, file, mime, _ ->
                            openCarefully(FileToOpen(name, mime, file)) { opened++ }
                        },
                        onShareFile = { _, _, _ -> },
                        onSaveFile = { _, _, _, _ -> },
                    )
                }
            }

            compose.waitUntil(5_000) {
                compose.onAllNodes(hasContentDescription("Clip.mp4.apk")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription("Clip.mp4.apk").performClick()
            assertRiskSheet(FileRisk.DISGUISED, "Clip.mp4.apk")
            assertEquals(0, opened)

            compose.onNodeWithText("Open anyway").performClick()
            compose.waitUntil(5_000) { opened == 1 }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `Player failure fallback entry point shows RiskExplained sheet inside always-dark theme`() {
        val apkTask = DownloadTask(
            id = 5,
            url = "https://example.com/Video.mp4.apk",
            pageUrl = "https://example.com",
            fileName = "Video.mp4.apk",
            mimeType = "application/vnd.android.package-archive",
            filePath = "/tmp/Video.mp4.apk",
            state = DownloadState.COMPLETED,
        )
        compose.setContent {
            ChayaTheme(darkTheme = true) {
                val openCarefully = rememberCarefulOpener()
                PlayerFailureOverlay(
                    failure = "Chaya can't play this file.",
                    onOpenElsewhere = { openCarefully(FileToOpen(apkTask)) { opened++ } },
                )
            }
        }

        compose.onNodeWithText("Open in another app").performClick()
        assertRiskSheet(FileRisk.DISGUISED, "Video.mp4.apk")
        assertEquals(0, opened)

        compose.onNodeWithText("Open anyway").performClick()
        compose.waitUntil(5_000) { opened == 1 }
    }

    @Test
    fun `uppercase I installer still shows RiskExplained sheet under Turkish locale`() {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
        try {
            tapOn("SETUP.MSI")
            assertRiskSheet(FileRisk.APP, "SETUP.MSI")
            assertEquals(0, opened)
            compose.onNodeWithText("Don't open").performClick()
            compose.waitForIdle()
            compose.onNodeWithText(FileRisk.APP.title).assertDoesNotExist()
            assertEquals(0, opened)
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun `disguised uppercase I decoy still shows DISGUISED sheet under Turkish locale`() {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
        try {
            tapOn("FILM.AVI.EXE")
            assertRiskSheet(FileRisk.DISGUISED, "FILM.AVI.EXE")
            assertEquals(0, opened)
            compose.onNodeWithText("Open anyway").performClick()
            compose.waitUntil(5_000) { opened == 1 }
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun `newly aligned Windows extension shows RiskExplained sheet`() {
        tapOn("Installer.appinstaller")
        assertRiskSheet(FileRisk.APP, "Installer.appinstaller")
        assertEquals(0, opened)
        compose.onNodeWithText("Don't open").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(FileRisk.APP.title).assertDoesNotExist()
        assertEquals(0, opened)
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w640dp-h360dp-land")
class RiskExplainedScrollTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Before
    fun setUp() {
        RuntimeEnvironment.setFontScale(2f)
    }

    @After
    fun tearDown() {
        RuntimeEnvironment.setFontScale(1f)
    }

    @Test
    fun `Don't open and Open anyway remain scrollable and reachable at 200 percent font scale in compact landscape`() {
        val longDisguisedName =
            "Very_Long_Documentary_Episode_01_Director_Cut_Final_Archive_\u202e4pm.apk"
        var opened = 0
        var dismissed = 0

        composeRule.setContent {
            ChayaTheme {
                RiskExplained(
                    name = longDisguisedName,
                    risk = FileRisk.DISGUISED,
                    onOpen = { opened++ },
                    onDismiss = { dismissed++ },
                )
            }
        }

        composeRule.onNodeWithText("Don't open")
            .performScrollTo()
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .performClick()

        composeRule.onNodeWithText("Open anyway")
            .performScrollTo()
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .performClick()

        assertEquals(1, dismissed)
        assertEquals(1, opened)
    }
}
