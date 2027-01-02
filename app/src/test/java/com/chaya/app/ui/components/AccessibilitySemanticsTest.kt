package com.chaya.app.ui.components

import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import com.chaya.app.ChayaApplication
import com.chaya.app.ai.AiModelActions
import com.chaya.app.ai.AiModelContent
import com.chaya.app.ai.AiSettings
import com.chaya.app.ai.Checking
import com.chaya.app.browser.NewTabPage
import com.chaya.app.browser.TabSummary
import com.chaya.app.database.HistoryEntity
import com.chaya.app.detection.MediaSheetModel
import com.chaya.app.detection.RankedMedia
import com.chaya.app.diagnostics.CrashReporter
import com.chaya.app.diagnostics.DiagnosticsScreen
import com.chaya.app.diagnostics.EngineSection
import com.chaya.app.diagnostics.InsightsSection
import com.chaya.app.download.DownloadError
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.downloads.DownloadActions
import com.chaya.app.downloads.DownloadsContent
import com.chaya.app.downloads.SaidSheet
import com.chaya.app.history.HistoryContent
import com.chaya.app.home.HomeContent
import com.chaya.app.library.LibraryGrid
import com.chaya.app.library.LibraryItem
import com.chaya.app.library.PictureViewer
import com.chaya.app.library.ViewerPage
import com.chaya.app.model.DetectedMedia
import com.chaya.app.model.DetectionSource
import com.chaya.app.model.MediaKind
import com.chaya.app.platform.ItemKind
import com.chaya.app.platform.EngineSets
import com.chaya.app.platform.LinkState
import com.chaya.app.platform.Platform
import com.chaya.app.platform.PlatformChoice
import com.chaya.app.platform.PlatformException
import com.chaya.app.platform.PlatformFormatFixtures
import com.chaya.app.platform.PlatformMatcher
import com.chaya.app.platform.PlatformMedia
import com.chaya.app.platform.PostItem
import com.chaya.app.platform.ProfileMatch
import com.chaya.app.speech.Making
import com.chaya.app.speech.OwnSpeech
import com.chaya.app.speech.SpeechModel
import com.chaya.app.streaming.StreamTrack
import com.chaya.app.subtitles.Chapter
import com.chaya.app.subtitles.Finding
import com.chaya.app.subtitles.LineSearch
import com.chaya.app.subtitles.SubtitlePipeline
import com.chaya.app.subtitles.SubtitlePipelineStage
import com.chaya.app.subtitles.Translating
import com.chaya.app.subtitles.VideoTranslations
import com.chaya.app.ui.player.ChapterSheet
import com.chaya.app.ui.player.ChosenBar
import com.chaya.app.ui.player.ExportPanel
import com.chaya.app.ui.player.Exporting
import com.chaya.app.ui.player.FixedBar
import com.chaya.app.ui.player.HighlightsSheet
import com.chaya.app.ui.player.MakeSubtitlesCard
import com.chaya.app.ui.player.PlayerFailureOverlay
import com.chaya.app.ui.player.PlayerSettingsSheet
import com.chaya.app.ui.player.SleepTimer
import com.chaya.app.ui.player.TranslateSheet
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Verifies TalkBack heading landmarks and live-region announcements across all 9 ModalBottomSheet surfaces,
 * TabGrid, the 7 audited screen section header groups, PictureViewer, and player async failure views.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AccessibilitySemanticsTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val isHeading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
    private val isPolite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    private val isAssertive = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Assertive)
    private val hasNoLiveRegion = SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion)

    private val youtubeMatch = PlatformMatcher.match("https://www.youtube.com/watch?v=dQw4w9WgXcQ")!!

    private fun sampleTask(
        id: Long,
        state: DownloadState,
        fileName: String = "clip_$id.mp4",
        error: DownloadError? = null,
        subtitlePipeline: SubtitlePipeline? = null,
        downloadedBytes: Long = 0L,
        totalBytes: Long = 1_000_000L,
    ) = DownloadTask(
        id = id,
        url = "https://cdn.example.com/$fileName",
        pageUrl = "https://site.example/watch",
        fileName = fileName,
        mimeType = "video/mp4",
        state = state,
        downloadedBytes = downloadedBytes,
        totalBytes = totalBytes,
        error = error,
        subtitlePipeline = subtitlePipeline,
    )

    // ---- TabGrid ---- //

    @Test
    fun `TabGrid exposes heading semantics on its tab count header`() {
        composeRule.setContent {
            TabGrid(
                tabs = listOf(
                    TabSummary(1, "Launch", "https://news.example/launch"),
                    TabSummary(2, "Weather", "https://weather.example/"),
                ),
                activeId = 1,
                onSelect = {},
                onClose = {},
                onNewTab = {},
                onCloseAll = {},
                onDismiss = {},
            )
        }

        composeRule.onNodeWithText("2 tabs").assert(isHeading)
    }

    // ---- ModalBottomSheet surfaces (all 9) ---- //

    @Test
    fun `DetectedMediaSheet exposes heading semantics on sheet title and section label`() {
        val main = RankedMedia(
            media = DetectedMedia(
                url = "https://cdn.example/main.mp4",
                pageUrl = "https://site.example",
                mimeType = "video/mp4",
                source = DetectionSource.NETWORK,
            ),
            kind = MediaKind.VIDEO,
            title = "Main video",
            subtitle = "1:00 · MP4",
            thumbnailUrl = null,
            durationSeconds = 60.0,
            videoHeight = 1080,
            isLikelyAd = false,
            score = 10,
        )
        val other = main.copy(
            media = main.media.copy(url = "https://cdn.example/other.mp3", mimeType = "audio/mpeg"),
            kind = MediaKind.AUDIO,
            title = "Theme song",
            score = 5,
        )
        composeRule.setContent {
            DetectedMediaSheet(
                model = MediaSheetModel(main, listOf(other), emptyList(), 0),
                onDismiss = {},
                onDownload = {},
            )
        }

        composeRule.onNodeWithText("Found on this page").assert(isHeading)
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("More on this page"))
        composeRule.onNodeWithText("More on this page").assert(isHeading)
    }

    @Test
    fun `AdBlockSheet exposes heading semantics on its title`() {
        composeRule.setContent {
            AdBlockSheet(
                site = "example.com",
                blocked = 4,
                enabled = true,
                blocksOnSite = true,
                ruleCount = 50_000,
                lastUpdated = null,
                onEnabledChange = {},
                onBlocksOnSiteChange = {},
                onDismiss = {},
            )
        }

        composeRule.onNodeWithText("Ad blocker").assert(isHeading)
    }

    @Test
    fun `ProfileSheet exposes heading semantics on account title`() {
        composeRule.setContent {
            ProfileSheet(
                profile = ProfileMatch(Platform.INSTAGRAM, "chaya_dev", "https://www.instagram.com/chaya_dev/"),
                signedIn = false,
                onSave = {},
                onSignIn = {},
                onDismiss = {},
            )
        }

        composeRule.onNodeWithText("@chaya_dev").assert(isHeading)
    }

    @Test
    fun `NotificationRationaleSheet exposes heading semantics on its title`() {
        composeRule.setContent {
            NotificationRationaleSheet(fileName = "clip.mp4", onAllow = {}, onNotNow = {})
        }

        composeRule.onNodeWithText("Track this download?").assert(isHeading)
    }

    @Test
    fun `QualitySelectorSheet exposes heading semantics and polite or assertive live regions across states`() {
        composeRule.setContent {
            QualitySelectorSheet(state = QualityPickerState.Loading, onDismiss = {}, onDownload = {})
        }
        composeRule.onNodeWithText("Choose quality").assert(isHeading)
        composeRule.onNodeWithText("Analyzing stream…").assert(isPolite)
    }

    @Test
    fun `QualitySelectorSheet Error exposes assertive live region and Ready exposes track headings`() {
        composeRule.setContent {
            QualitySelectorSheet(
                state = QualityPickerState.Error("Could not read tracks"),
                onDismiss = {},
                onDownload = {},
            )
        }
        composeRule.onNodeWithText("Choose quality").assert(isHeading)
        composeRule.onNodeWithText("Could not read tracks").assert(isAssertive)
    }

    @Test
    fun `QualitySelectorSheet Ready exposes heading semantics on Video and Audio section headers`() {
        val tracks = listOf(
            StreamTrack(rendererType = 2, label = "1080p", streamKeys = emptyList(), height = 1080, bitrate = 6_000_000),
            StreamTrack(rendererType = 1, label = "English", streamKeys = emptyList()),
        )
        composeRule.setContent {
            QualitySelectorSheet(
                state = QualityPickerState.Ready(tracks, "https://cdn.example/s.m3u8", "application/vnd.apple.mpegurl"),
                onDismiss = {},
                onDownload = {},
            )
        }
        composeRule.onNodeWithText("Choose quality").assert(isHeading)
        composeRule.onNodeWithText("Video").assert(isHeading)
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Audio"))
        composeRule.onNodeWithText("Audio").assert(isHeading)
    }

    @Test
    fun `PlatformSheet Looking exposes heading and polite live region`() {
        composeRule.setContent {
            PlatformSheet(
                state = LinkState.Looking(youtubeMatch),
                onDismiss = {},
                onRetry = {},
                onRetryWithSignIn = {},
            )
        }

        composeRule.onNodeWithText("Finding the video…")
            .assert(isHeading)
            .assert(isPolite)
    }

    @Test
    fun `PlatformSheet Found exposes heading on media title`() {
        val choice = PlatformChoice(
            label = "1080p",
            detail = "MP4",
            quality = 1080,
            file = PlatformFormatFixtures.format(id = "1080p", ext = "mp4", width = 1920, height = 1080),
            audioToMerge = null,
            isAudioOnly = false,
        )
        composeRule.setContent {
            PlatformSheet(
                state = LinkState.Found(
                    match = youtubeMatch,
                    media = PlatformMedia(
                        id = "dQw4w9WgXcQ",
                        title = "Never Gonna Give You Up",
                        author = "Rick Astley",
                        durationSeconds = 213.0,
                        thumbnailUrl = null,
                        pageUrl = youtubeMatch.url,
                        extractor = "Youtube",
                        isLive = false,
                        formats = emptyList(),
                    ),
                    choices = listOf(choice),
                ),
                onDismiss = {},
                onRetry = {},
                onRetryWithSignIn = {},
            )
        }

        composeRule.onNodeWithText("Never Gonna Give You Up").assert(isHeading)
    }

    @Test
    fun `PlatformSheet FoundPost exposes heading on post title`() {
        val postMatch = PlatformMatcher.match("https://www.instagram.com/p/Cabc123/")!!
        composeRule.setContent {
            PlatformSheet(
                state = LinkState.FoundPost(
                    match = postMatch,
                    media = PlatformMedia(
                        id = "post1",
                        title = "Gallery post title",
                        author = "Creator",
                        durationSeconds = null,
                        thumbnailUrl = null,
                        pageUrl = postMatch.url,
                        extractor = "Instagram",
                        isLive = false,
                        formats = emptyList(),
                        items = listOf(
                            PostItem(url = "https://cdn.example/1.jpg", ext = "jpg", kind = ItemKind.PICTURE, width = 1, height = 1),
                            PostItem(url = "https://cdn.example/2.jpg", ext = "jpg", kind = ItemKind.PICTURE, width = 1, height = 1),
                        ),
                    ),
                ),
                onDismiss = {},
                onRetry = {},
                onRetryWithSignIn = {},
            )
        }

        composeRule.onNodeWithText("Gallery post title").assert(isHeading)
        composeRule.onNodeWithContentDescription("Save picture 1 of 2")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        composeRule.onNodeWithContentDescription("Save picture 2 of 2")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
    }

    @Test
    fun `PlatformSheet Failed exposes heading and assertive live region on error message`() {
        val problem = PlatformException(PlatformException.Kind.PRIVATE)
        composeRule.setContent {
            PlatformSheet(
                state = LinkState.Failed(
                    match = youtubeMatch,
                    problem = problem,
                    signInMayHelp = true,
                ),
                onDismiss = {},
                onRetry = {},
                onRetryWithSignIn = {},
            )
        }

        composeRule.onNodeWithText("Couldn't get this video").assert(isHeading)
        composeRule.onNodeWithText(problem.message!!).assert(isAssertive)
    }

    @Test
    fun `SaidSheet exposes heading semantics on summary and video titles`() {
        val results = LineSearch.Results(
            hits = listOf(
                LineSearch.Hit(id = 1L, title = "Intro Video", language = "en", start = 12_000L, end = 15_000L, text = "hello world", marks = listOf(0 until 5)),
                LineSearch.Hit(id = 1L, title = "Intro Video", language = "en", start = 30_000L, end = 33_000L, text = "say hello again", marks = listOf(4 until 9)),
            ),
            total = 2,
        )
        composeRule.setContent {
            SaidSheet(results = results, onPlay = {}, onDismiss = {})
        }

        composeRule.onNodeWithText("Said 2 times in 1 video").assert(isHeading)
        composeRule.onNodeWithText("Intro Video").assert(isHeading)
    }

    @Test
    fun `ChapterSheet exposes heading semantics on CHAPTERS`() {
        composeRule.setContent {
            ChapterSheet(
                chapters = listOf(Chapter(title = "Opening", start = 0L, end = 60_000L)),
                current = 0,
                onSeek = {},
                onDismiss = {},
            )
        }

        composeRule.onNodeWithText("Chapters").assert(isHeading)
    }

    @Test
    fun `PlayerSettingsSheet exposes heading semantics on Playback speed and Sleep timer`() {
        composeRule.setContent {
            PlayerSettingsSheet(
                speed = 1f,
                onSpeed = {},
                loop = false,
                onLoop = {},
                sleep = SleepTimer.Off,
                nowMs = 0L,
                onSleep = {},
                onLock = {},
                onDismiss = {},
            )
        }

        composeRule.onNodeWithText("Playback speed").assert(isHeading)
        composeRule.onNodeWithText("Sleep timer").assert(isHeading)
    }

    // ---- 7 audited screen section header groups + dynamic live regions ---- //

    @Test
    fun `Home's sheet exposes heading semantics on its title and what it holds`() {
        val tasks = listOf(sampleTask(1, DownloadState.FAILED, fileName = "first.mp4"), sampleTask(2, DownloadState.COMPLETED, fileName = "second.mp4"))
        composeRule.setContent {
            HomeContent(tasks = tasks, files = null, onPlace = {}, actions = DownloadActions())
        }
        composeRule.onNodeWithContentDescription("Nothing is saving, 1 didn't save").performClick()

        composeRule.onNodeWithText("Nothing is saving").assert(isHeading)
        composeRule.onNodeWithText("Didn't save").assert(isHeading)
    }

    @Test
    fun `BrowserChrome NewTabPage exposes heading semantics on Quick sites`() {
        composeRule.setContent {
            NewTabPage(
                visible = true,
                showOnboardingHint = false,
                onDismissOnboardingHint = {},
                onSelectUrl = {},
            )
        }

        composeRule.onNodeWithText("Quick sites").assert(isHeading)
    }

    @Test
    fun `LibraryGrid exposes heading semantics on day headers`() {
        val item = LibraryItem.Single(sampleTask(1, DownloadState.COMPLETED, fileName = "demo.mp4"))
        composeRule.setContent {
            LibraryGrid(
                state = rememberLazyGridState(),
                items = listOf(item),
                selected = emptySet(),
                unfinished = 0,
                files = null,
                onShowList = {},
                onOpen = {},
                onToggle = {},
            )
        }

        composeRule.onNodeWithText("Today").assert(isHeading)
    }

    @Test
    fun `DownloadsScreen exposes polite live region on EmptyDownloads`() {
        composeRule.setContent {
            DownloadsContent(
                tasks = emptyList(),
                grid = false,
                onGridChange = {},
                files = null,
                actions = DownloadActions(),
            )
        }

        composeRule.onNodeWithText("Nothing saved yet").assert(isPolite)
    }

    @Test
    fun `DownloadsScreen exposes heading on sections, assertive live region on failures, and no live region on progress`() {
        val failed = sampleTask(
            id = 1,
            state = DownloadState.FAILED,
            fileName = "broken.mp4",
            error = DownloadError.Network(java.io.IOException("Connection dropped")),
        )
        val subtitleFailed = sampleTask(
            id = 2,
            state = DownloadState.COMPLETED,
            fileName = "subs_broken.mp4",
            subtitlePipeline = SubtitlePipeline(
                makeSubtitles = true,
                targetLanguage = null,
                stage = SubtitlePipelineStage.FAILED,
                error = "Model crashed",
            ),
        )
        val active = sampleTask(
            id = 3,
            state = DownloadState.DOWNLOADING,
            fileName = "running.mp4",
            downloadedBytes = 500_000L,
            totalBytes = 1_000_000L,
        )
        composeRule.setContent {
            DownloadsContent(
                tasks = listOf(active, failed, subtitleFailed),
                grid = false,
                onGridChange = {},
                files = null,
                actions = DownloadActions(),
            )
        }

        composeRule.onNodeWithText("In progress").assert(isHeading)
        composeRule.onNodeWithText("50%").assert(hasNoLiveRegion)

        val expectedFailureLine = "Failed · ${failed.error!!.userMessage}"
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Needs attention"))
        composeRule.onNodeWithText("Needs attention").assert(isHeading)
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(expectedFailureLine))
        composeRule.onNodeWithText(expectedFailureLine).assert(isAssertive)

        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Failed · Model crashed"))
        composeRule.onNodeWithText("Failed · Model crashed").assert(isAssertive)
    }

    @Test
    fun `AiModelScreen exposes heading semantics and polite or assertive live regions for checking states`() {
        composeRule.setContent {
            AiModelContent(
                settings = AiSettings(service = "openai", model = "gpt-4o-mini"),
                keySaved = true,
                models = emptyList(),
                checking = Checking.Asking,
                onNavigateBack = {},
                actions = AiModelActions(),
                own = OwnSpeech(address = "http://192.168.1.5:8000/v1", model = "whisper"),
                ownChecking = Checking.Asking,
            )
        }

        composeRule.onNodeWithText("Service for translation and highlights").assert(isHeading)
        composeRule.onNodeWithText("Asking OpenAI…").performScrollTo().assert(isPolite)
        composeRule.onNodeWithText("Subtitles from another service").performScrollTo().assert(isHeading)
        composeRule.onNodeWithText("Sending a second of silence…").performScrollTo().assert(isPolite)
    }

    @Test
    fun `AiModelScreen exposes polite live region on success and assertive live region on failure`() {
        composeRule.setContent {
            AiModelContent(
                settings = AiSettings(service = "openai", model = "gpt-4o-mini"),
                keySaved = true,
                models = emptyList(),
                checking = Checking.Said("OpenAI answered in 0.4 s.", worked = true),
                onNavigateBack = {},
                actions = AiModelActions(),
                own = OwnSpeech(address = "http://192.168.1.5:8000/v1", model = "whisper"),
                ownChecking = Checking.Said("Connection refused", worked = false),
            )
        }

        composeRule.onNodeWithText("OpenAI answered in 0.4 s.").performScrollTo().assert(isPolite)
        composeRule.onNodeWithText("Connection refused").performScrollTo().assert(isAssertive)
    }

    @Test
    fun `DiagnosticsScreen and EngineSection expose heading semantics on Crash reports and Video-site engine`() {
        val app = RuntimeEnvironment.getApplication() as ChayaApplication
        val report = CrashReporter.writeReport(
            app,
            app.eventLog,
            Thread.currentThread(),
            RuntimeException("test crash"),
            fileName = "crash-accessibility-test.log",
        )
        try {
            composeRule.setContent {
                DiagnosticsScreen(onNavigateBack = {})
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Crash reports").assert(isHeading)
            composeRule.onNodeWithText("Video-site engine").assert(isHeading)
        } finally {
            report?.delete()
        }
    }

    @Test
    fun `EngineSection standalone exposes heading semantics on Video-site engine`() {
        composeRule.setContent {
            EngineSection(
                status = EngineSets.EngineStatus(
                    versions = mapOf("yt-dlp" to "2026.1.1"),
                    fromApp = true,
                    started = true,
                    waiting = null,
                    checkedAt = null,
                    note = null,
                    updatesOn = true,
                ),
                onUpdatesChange = {},
            )
        }

        composeRule.onNodeWithText("Video-site engine").assert(isHeading)
    }

    @Test
    fun `HistoryScreen exposes heading semantics on day headers`() {
        val now = Instant.parse("2026-10-10T12:00:00Z").toEpochMilli()
        val rows = listOf(
            HistoryEntity("https://news.example/launch", "Launch", Instant.parse("2026-10-10T09:00:00Z").toEpochMilli(), 1),
            HistoryEntity("https://recipes.example/soup", "Soup", Instant.parse("2026-10-09T20:00:00Z").toEpochMilli(), 1),
        )
        composeRule.setContent {
            HistoryContent(
                rows = rows,
                recording = true,
                onRecordingChange = {},
                onOpen = {},
                onDelete = {},
                onClear = {},
                onNavigateBack = {},
                now = now,
                zone = ZoneOffset.UTC,
            )
        }

        composeRule.onNodeWithText("Today").assert(isHeading)
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Yesterday"))
        composeRule.onNodeWithText("Yesterday").assert(isHeading)
    }

    // ---- PictureViewer ---- //

    @Test
    fun `PictureViewer exposes polite live region on page counter`() {
        composeRule.setContent {
            PictureViewer(
                pages = listOf(
                    ViewerPage(key = "1", title = "Photo 1", model = null),
                    ViewerPage(key = "2", title = "Photo 2", model = null),
                ),
                start = 0,
                onClose = {},
                onShare = {},
                onPlay = {},
            )
        }

        composeRule.onNodeWithText("1 of 2").assert(isPolite)
    }

    // ---- Player async failure messages + headings ---- //

    @Test
    fun `SpeechViews Making Failed exposes assertive live region`() {
        composeRule.setContent {
            MakeSubtitlesCard(
                state = Making.Failed("Could not download speech model"),
                fetched = { false },
                onMake = {},
                onStop = {},
            )
        }

        composeRule.onNodeWithText("Could not download speech model").assert(isAssertive)
    }

    @Test
    fun `TranslateViews Translating Failed exposes heading and assertive live region`() {
        composeRule.setContent {
            TranslateSheet(
                from = "en",
                translations = VideoTranslations(emptyList(), null),
                state = Translating.Failed("API key rejected"),
                onTranslate = {},
                onStop = {},
                onShow = {},
                onSetUp = {},
                onDismiss = {},
            )
        }

        composeRule.onNodeWithText("Translate from English into").assert(isHeading)
        composeRule.onNodeWithText("API key rejected").assert(isAssertive)
    }

    @Test
    fun `HighlightViews Finding Failed exposes heading and assertive live region`() {
        composeRule.setContent {
            HighlightsSheet(
                found = null,
                state = Finding.Failed("Model timed out"),
                onPlay = {},
                onFind = {},
                onStop = {},
                onSetUp = {},
                onDismiss = {},
            )
        }

        composeRule.onNodeWithText("Find the moments worth watching").assert(isHeading)
        composeRule.onNodeWithText("Model timed out").assert(isAssertive)
    }

    @Test
    fun `ExportViews Exporting Failed exposes heading and assertive live region`() {
        composeRule.setContent {
            ExportPanel(
                hasSubtitles = true,
                state = Exporting.Failed("Not enough storage space"),
                onExport = { _, _, _ -> },
                onStop = {},
                onShare = { _, _ -> },
                onSave = { _, _ -> },
            )
        }

        composeRule.onNodeWithText("Save as").assert(isHeading)
        composeRule.onNodeWithText("Not enough storage space").assert(isAssertive)
    }

    // ---- Player live regions & split-phase progress counters ---- //

    @Test
    fun `FixedBar exposes polite live region on confirmation status text`() {
        composeRule.setContent {
            FixedBar(said = "Lines moved 0.5 s later.", canUndo = true, onUndo = {})
        }

        composeRule.onNodeWithText("Lines moved 0.5 s later.").assert(isPolite)
        composeRule.onNodeWithText("Undo").assert(hasNoLiveRegion)
    }

    @Test
    fun `PlayerFailureOverlay exposes assertive live region on custom and fallback messages`() {
        composeRule.setContent {
            PlayerFailureOverlay(failure = "This file looks damaged or incomplete.", onOpenElsewhere = {})
        }

        composeRule.onNodeWithText("This file looks damaged or incomplete.").assert(isAssertive)
        composeRule.onNodeWithText("Open in another app").assert(hasNoLiveRegion)
    }

    @Test
    fun `PlayerFailureOverlay exposes assertive live region on default message when failure is null`() {
        composeRule.setContent {
            PlayerFailureOverlay(failure = null, onOpenElsewhere = {})
        }

        composeRule.onNodeWithText("Chaya can't play this file.").assert(isAssertive)
    }

    @Test
    fun `SpeechViews Making Waiting exposes polite live region`() {
        composeRule.setContent {
            MakeSubtitlesCard(state = Making.Waiting, fetched = { true }, onMake = {}, onStop = {})
        }

        composeRule.onNodeWithText("Waiting for the video before it").assert(isPolite)
    }

    @Test
    fun `SpeechViews Making Fetching exposes polite live region on phase label and omits it on MB counter`() {
        composeRule.setContent {
            MakeSubtitlesCard(
                state = Making.Fetching(SpeechModel.NANO, done = 25_000_000L, total = 335_000_000L),
                fetched = { false },
                onMake = {},
                onStop = {},
            )
        }

        composeRule.onNodeWithText("Fetching the Cohere Nano model").assert(isPolite)
        composeRule.onNodeWithText(" · 25 of 335 MB").assert(hasNoLiveRegion)
    }

    @Test
    fun `SpeechViews Making Listening on phone exposes polite live region on phase label and omits it on percentage`() {
        composeRule.setContent {
            MakeSubtitlesCard(
                state = Making.Listening(percent = 42, service = null),
                fetched = { true },
                onMake = {},
                onStop = {},
            )
        }

        composeRule.onNodeWithText("Listening").assert(isPolite)
        composeRule.onNodeWithText(" · 42%").assert(hasNoLiveRegion)
    }

    @Test
    fun `SpeechViews Making Listening with cloud service exposes polite live region on phase label and omits it on percentage`() {
        composeRule.setContent {
            MakeSubtitlesCard(
                state = Making.Listening(percent = 65, service = "Groq"),
                fetched = { true },
                onMake = {},
                onStop = {},
            )
        }

        composeRule.onNodeWithText("Groq is listening").assert(isPolite)
        composeRule.onNodeWithText(" · 65%").assert(hasNoLiveRegion)
    }

    @Test
    fun `TranslateViews Translating Running exposes polite live region on language label and omits it on line counter`() {
        composeRule.setContent {
            TranslateSheet(
                from = "en",
                translations = VideoTranslations(emptyList(), null),
                state = Translating.Running(to = "es", model = "Groq · llama", done = 40, total = 120),
                onTranslate = {},
                onStop = {},
                onShow = {},
                onSetUp = {},
                onDismiss = {},
            )
        }

        composeRule.onNodeWithText("Translating into Spanish").assert(isPolite)
        composeRule.onNodeWithText(" · 40 of 120 lines").assert(hasNoLiveRegion)
    }

    @Test
    fun `HighlightViews Finding Running exposes polite live region`() {
        composeRule.setContent {
            HighlightsSheet(
                found = null,
                state = Finding.Running,
                onPlay = {},
                onFind = {},
                onStop = {},
                onSetUp = {},
                onDismiss = {},
            )
        }

        composeRule.onNodeWithText("Finding highlights…").assert(isPolite)
    }

    @Test
    fun `ExportViews Exporting Running exposes polite live region on phase label and omits it on percentage`() {
        composeRule.setContent {
            ExportPanel(
                hasSubtitles = true,
                state = Exporting.Running(progress = 0.55f),
                onExport = { _, _, _ -> },
                onStop = {},
                onShare = { _, _ -> },
                onSave = { _, _ -> },
            )
        }

        composeRule.onNodeWithText("Making the clip").assert(isPolite)
        composeRule.onNodeWithText(" · 55%").assert(hasNoLiveRegion)
    }

    @Test
    fun `ExportViews Exporting Done exposes polite live region on output file name`() {
        composeRule.setContent {
            ExportPanel(
                hasSubtitles = true,
                state = Exporting.Done(File("Clip 1.mp4"), "video/mp4"),
                onExport = { _, _, _ -> },
                onStop = {},
                onShare = { _, _ -> },
                onSave = { _, _ -> },
            )
        }

        composeRule.onNodeWithText("Clip 1.mp4").assert(isPolite)
    }

    @Test
    fun `ClipViews ChosenBar exposes merged polite live region in normal text layout`() {
        composeRule.setContent {
            ChosenBar(count = 3, start = 12_000L, end = 31_000L, onClip = {}, onFix = null, onCancel = {})
        }

        composeRule.onNodeWithText("3 lines").assert(isPolite)
        composeRule.onNodeWithText("0:12–0:31 · 19 s").assert(isPolite)
        composeRule.onNodeWithText("Clip").assert(hasNoLiveRegion)
    }

    @Test
    fun `ClipViews ChosenBar exposes merged polite live region in large text layout`() {
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
                ChosenBar(count = 1, start = 5_000L, end = 19_000L, onClip = {}, onFix = {}, onCancel = {})
            }
        }

        composeRule.onNodeWithText("1 line").assert(isPolite)
        composeRule.onNodeWithText("0:05–0:19 · 14 s").assert(isPolite)
        composeRule.onNodeWithText("Clip").assert(hasNoLiveRegion)
    }

    @Test
    fun `DiagnosticsScreen InsightsSection exposes polite live region on Computing placeholder`() {
        composeRule.setContent {
            InsightsSection(expanded = true, insights = null, onToggle = {})
        }

        composeRule.onNodeWithText("Computing…").assert(isPolite)
    }

    @Test
    fun `TabGrid exposes polite live region on empty tabs and empty search states`() {
        composeRule.setContent {
            TabGrid(
                tabs = emptyList(),
                activeId = -1L,
                onSelect = {},
                onClose = {},
                onNewTab = {},
                onCloseAll = {},
                onDismiss = {},
            )
        }

        composeRule.onNodeWithText("No tabs open").assert(isPolite)
    }

    @Test
    fun `TabGrid exposes polite live region when search filters to zero matches`() {
        composeRule.setContent {
            TabGrid(
                tabs = listOf(
                    TabSummary(1, "Launch", "https://news.example/launch"),
                    TabSummary(2, "Weather", "https://weather.example/"),
                ),
                activeId = 1,
                onSelect = {},
                onClose = {},
                onNewTab = {},
                onCloseAll = {},
                onDismiss = {},
            )
        }

        composeRule.onNode(hasSetTextAction()).performTextInput("zzzz")
        composeRule.onNodeWithText("No tab matches “zzzz”").assert(isPolite)
    }
}
