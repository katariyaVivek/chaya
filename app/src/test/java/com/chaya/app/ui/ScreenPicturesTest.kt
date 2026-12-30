package com.chaya.app.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.HardwareRenderer
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.graphics.Shader
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.Looper
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.asImage
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.SuccessResult
import com.chaya.app.browser.AddressBar
import com.chaya.app.browser.NewTabPage
import com.chaya.app.database.HistoryEntity
import com.chaya.app.detection.MediaSheetModel
import com.chaya.app.detection.RankedMedia
import com.chaya.app.download.DownloadError
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.downloads.DownloadActions
import com.chaya.app.downloads.DownloadsContent
import com.chaya.app.downloads.DownloadsMenu
import com.chaya.app.filesearch.FileQuery
import com.chaya.app.filesearch.FileSearchContent
import com.chaya.app.filesearch.FileSearchRun
import com.chaya.app.filesearch.FileSource
import com.chaya.app.filesearch.FoundAs
import com.chaya.app.filesearch.FoundFile
import com.chaya.app.filesearch.MySitesContent
import com.chaya.app.filesearch.SearchKind
import com.chaya.app.filesearch.SearchProblem
import com.chaya.app.filesearch.SiteProblem
import com.chaya.app.filesearch.SiteState
import com.chaya.app.filesearch.SourceAnswer
import com.chaya.app.history.HistoryContent
import com.chaya.app.home.HomeContent
import com.chaya.app.model.DetectedMedia
import com.chaya.app.model.DetectionSource
import com.chaya.app.model.MediaKind
import com.chaya.app.platform.LinkState
import com.chaya.app.platform.PlatformChoice
import com.chaya.app.platform.PlatformFormatFixtures
import com.chaya.app.platform.PlatformMatcher
import com.chaya.app.platform.PlatformMedia
import com.chaya.app.settings.SettingsContent
import com.chaya.app.ui.components.DetectedMediaSheet
import com.chaya.app.ui.components.PlatformSheet
import com.chaya.app.ui.navigation.CoverFlights
import com.chaya.app.ui.navigation.CoversOf
import com.chaya.app.ui.navigation.chayaNavEnterTransition
import com.chaya.app.ui.navigation.chayaNavExitTransition
import com.chaya.app.ui.navigation.chayaNavPopEnterTransition
import com.chaya.app.ui.player.PlayerPoster
import com.chaya.app.ui.player.Watched
import com.chaya.app.ui.theme.ChayaTheme
import com.chaya.app.ui.theme.PageMargin
import com.chaya.app.ui.theme.PlayerBackdrop
import com.chaya.app.ui.theme.ThemeMode
import com.chaya.app.update.AppUpdateState
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Draws Chaya's screens to PNGs, by day, by night and on a narrow phone with text at twice its size, so a change to how it looks is
 * looked at before it ships, with no phone. Skipped unless asked for (docs/BUILD_AND_TEST.md, Pictures of the screens):
 *
 *     CHAYA_SCREENS=/tmp/screens gradle testDebugUnitTest --tests '*ScreenPicturesTest'
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class ScreenPicturesTest {

    @get:Rule
    val composeRule = createComposeRule()

    private data class Look(val name: String, val dark: Boolean, val fontScale: Float = 1f, val width: Int = 412)

    private val looks = listOf(Look("day", false), Look("night", true), Look("large", true, 2f, 360))

    private val out: File? = System.getenv("CHAYA_SCREENS")?.let(::File)

    private val dir = Files.createTempDirectory("chaya-pictures").toFile()

    private val now = System.currentTimeMillis()

    /** A small painted landscape, so the pictures on the screens look like pictures. */
    private val pictures = mutableMapOf<String, Bitmap>()

    private fun picture(name: String, wide: Int, tall: Int, sky: Int, low: Int, hill: Int, sunAt: Float): String {
        val bitmap = Bitmap.createBitmap(wide, tall, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(0f, 0f, 0f, tall.toFloat(), sky, low, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, wide.toFloat(), tall.toFloat(), paint)
        paint.shader = null
        paint.color = 0xFFFFF1D6.toInt()
        canvas.drawCircle(wide * sunAt, tall * 0.42f, minOf(wide, tall) * 0.1f, paint)
        listOf(0.62f to 0x99, 0.74f to 0xCC, 0.86f to 0xFF).forEachIndexed { i, (top, alpha) ->
            paint.color = (hill and 0xFFFFFF) or (alpha shl 24)
            val path = Path().apply {
                moveTo(0f, tall * top)
                cubicTo(wide * 0.3f, tall * (top - 0.16f + i * 0.05f), wide * 0.55f, tall * (top + 0.1f), wide.toFloat(), tall * (top - 0.08f))
                lineTo(wide.toFloat(), tall.toFloat())
                lineTo(0f, tall.toFloat())
                close()
            }
            canvas.drawPath(path, paint)
        }
        return "https://pictures.example/$name.png".also { pictures[it] = bitmap }
    }

    private fun video(
        id: Long, title: String, picture: String?, page: String, megabytes: Long, height: Int = 1080,
        state: DownloadState = DownloadState.COMPLETED, done: Long = megabytes, daysAgo: Long = 0,
    ) = DownloadTask(
        id = id, url = "https://cdn.example/$id", pageUrl = page, fileName = "$title.mp4", mimeType = "video/mp4", state = state,
        filePath = File(dir, "$id.mp4").path, createdAt = now - daysAgo * 86_400_000 - id * 60_000,
        updatedAt = now - daysAgo * 86_400_000 - id * 60_000, title = title, thumbnailUrl = picture, qualityHeight = height,
        totalBytes = megabytes * 1_000_000, downloadedBytes = done * 1_000_000,
    )

    private val tasks by lazy {
        val dusk = picture("dusk", 1280, 720, 0xFF27335E.toInt(), 0xFFE58B5A.toInt(), 0xFF1D1B33.toInt(), 0.68f)
        val sea = picture("sea", 1280, 720, 0xFF7FB6C9.toInt(), 0xFFF3E2C2.toInt(), 0xFF245468.toInt(), 0.3f)
        val wood = picture("wood", 720, 1280, 0xFFBFD0B0.toInt(), 0xFFEFE7C4.toInt(), 0xFF2F4A35.toInt(), 0.5f)
        val rose = picture("rose", 1280, 720, 0xFF8E5A7B.toInt(), 0xFFF0B8A0.toInt(), 0xFF402338.toInt(), 0.8f)
        listOf(
            video(1, "Walking the ridge at dusk", dusk, "https://www.youtube.com/watch?v=1", 412),
            video(2, "Sea fog, first light", sea, "https://www.youtube.com/watch?v=2", 96, 720),
            video(3, "The old wood in June", wood, "https://www.instagram.com/reel/3/", 24),
            video(4, "Evening over the salt flats", rose, "https://example-news.com/flats", 188, daysAgo = 1),
            DownloadTask(
                id = 5, url = "https://cdn.example/5", pageUrl = "https://example.com/a", fileName = "Field recording.m4a",
                mimeType = "audio/mp4", state = DownloadState.COMPLETED, filePath = File(dir, "5.m4a").path,
                createdAt = now - 90_000_000, updatedAt = now - 90_000_000, title = "Field recording", totalBytes = 8_400_000, downloadedBytes = 8_400_000,
            ),
        )
    }

    private val saving by lazy {
        video(9, "How the lighthouse was moved", null, "https://www.youtube.com/watch?v=9", 240, state = DownloadState.DOWNLOADING, done = 96)
    }

    private val failed by lazy {
        video(10, "Rain on a tin roof", null, "https://www.tiktok.com/@a/video/10", 30, state = DownloadState.FAILED)
            .copy(error = DownloadError.Network(java.io.IOException()))
    }

    private val availableUpdate = AppUpdateState.Available(
        version = "0.7.0",
        releaseUrl = "https://github.com/katariyaVivek/chaya/releases/tag/v0.7.0",
    )

    @Composable
    private fun Home(
        tasks: List<DownloadTask>,
        watched: Map<Long, Watched> = emptyMap(),
        updateState: AppUpdateState = AppUpdateState.Unknown,
    ) = HomeContent(
        tasks = tasks,
        watched = watched,
        files = null,
        onPlace = {},
        actions = DownloadActions(),
        updateState = updateState,
    )

    private val screens: List<Pair<String, @Composable (Look) -> Unit>> = listOf(
        "home-first" to { _ -> Home(emptyList()) },
        "home" to { _ -> Home(tasks) },
        "home-update" to { _ -> Home(tasks + saving + failed, updateState = availableUpdate) },
        // A video left part-way leads, one is saving and one did not save
        "home-continue" to { _ -> Home(tasks + saving + failed, mapOf(3L to Watched(20_000, 90_000, 0))) },
        "home-sound" to { _ -> Home(tasks.filter { it.id == 5L }) },
        "home-end" to { _ -> Home(tasks) },
        "sheet-home" to { _ -> Home(tasks + saving + failed) },
        "sheet-home-idle" to { _ -> Home(tasks.filter { it.id == 4L }) },
        "library-grid" to { _ -> Library(tasks, grid = true) },
        "library-list" to { _ -> Library(tasks + saving, grid = false) },
        // A search with a slip in it: the nearest title, said to be a guess
        "library-closest" to { _ -> Library(tasks, grid = true) },
        "settings" to { look ->
            SettingsContent(
                if (look.dark) ThemeMode.DARK else ThemeMode.LIGHT, SnackbarHostState(), onNavigateBack = {}, onAppearance = {},
                onAiModel = {}, onSpeechModels = {}, onDiagnostics = {},
            )
        },
        "settings-update" to { look ->
            SettingsContent(
                if (look.dark) ThemeMode.DARK else ThemeMode.LIGHT, SnackbarHostState(), onNavigateBack = {}, onAppearance = {},
                onAiModel = {}, onSpeechModels = {}, onDiagnostics = {}, updateState = availableUpdate,
            )
        },
        "history" to { _ ->
            HistoryContent(
                rows = listOf(
                    HistoryEntity("https://example-news.com/flats", "Evening over the salt flats", now - 3_600_000, 1),
                    HistoryEntity("https://www.youtube.com/watch?v=1", "Walking the ridge at dusk", now - 7_200_000, 2),
                    HistoryEntity("https://en.wikipedia.org/wiki/Shadow", "Shadow", now - 100_000_000, 1),
                ),
                recording = true, onRecordingChange = {}, onOpen = {}, onDelete = {}, onClear = {}, onNavigateBack = {}, now = now,
            )
        },
        "new-tab" to { _ ->
            Column {
                Spacer(Modifier.height(8.dp))
                AddressBar("", homeVisible = true, input = "", onInputChange = {}, onGo = {}, onPaste = {}, onReload = {}, modifier = Modifier.padding(horizontal = PageMargin))
                NewTabPage(visible = true, showOnboardingHint = true, onDismissOnboardingHint = {}, onSelectUrl = {})
            }
        },
        "find-files" to { _ ->
            fun file(name: String, source: FileSource, score: Int, kind: SearchKind, host: String, bytes: Long) = FoundFile(
                name = name, url = "https://$host/$name", source = source, kind = kind, score = score, host = host, sizeBytes = bytes,
            )
            val found = listOf(
                file("Night of the Living Dead.mp4", FileSource.ARCHIVE, 100, SearchKind.VIDEO, "archive.org", 851_500_000),
                file("night_of_the_living_dead_1968_restored_full_feature.mkv", FileSource.ODCRAWLER, 94, SearchKind.VIDEO, "films.example.org", 2_410_000_000),
                file("Night of the Living Dead (script).pdf", FileSource.ODCRAWLER, 90, SearchKind.DOCUMENT, "papers.example.org", 1_240_000),
            )
            val more = listOf(
                file("Night of the Living Dead (1968), whole film", FileSource.SITES, 92, SearchKind.VIDEO, "youtube.com", 0)
                    .copy(foundAs = FoundAs.VIDEO_PAGE, durationSeconds = 5760.0, title = "Film Classics", thumbnailUrl = tasks[1].thumbnailUrl),
                file("Night of the Living Dead 1080p", FileSource.TORRENTS, 91, SearchKind.VIDEO, "", 1_900_000_000)
                    .copy(foundAs = FoundAs.TORRENT, seeds = 214, dateSeconds = 1_700_000_000),
                file("How Night of the Living Dead was made", FileSource.MINE, 85, SearchKind.VIDEO, "films.example.org", 0)
                    .copy(foundAs = FoundAs.PAGE, thumbnailUrl = tasks[2].thumbnailUrl),
            )
            val query = FileQuery("nigth of the livng dead")
            FileSearchContent(
                initial = query,
                run = FileSearchRun(
                    1, query,
                    more.associate { it.source to SourceAnswer.Found(listOf(it)) } + mapOf(
                        FileSource.ODCRAWLER to SourceAnswer.Found(found.filter { it.source == FileSource.ODCRAWLER }),
                        FileSource.ARCHIVE to SourceAnswer.Found(found.filter { it.source == FileSource.ARCHIVE }),
                        FileSource.EYEDEX to SourceAnswer.Failed(SearchProblem.NETWORK),
                        FileSource.NASA to SourceAnswer.Looking,
                    ),
                ),
                hasSites = true, saved = setOf(found[0].url), onSearch = {}, onTryAgain = {}, onSave = {}, onOpenPage = {}, onLookUp = {},
                onTorrent = {}, onManageSites = {}, onNavigateBack = {},
            )
        },
        "find-files-sites" to { _ ->
            Column(Modifier.padding(PageMargin), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MySitesContent(
                    listOf("https://films.example.org/pub/", "https://www.youtube.com/@NASA", "https://example-news.com/"),
                    mapOf(
                        "https://films.example.org/pub/" to SiteState.Known(1240, whole = false),
                        "https://www.youtube.com/@NASA" to SiteState.Known(300, whole = true),
                        "https://example-news.com/" to SiteState.Unread(SiteProblem.EMPTY),
                    ),
                    onAdd = {}, onRemove = {},
                )
            }
        },
        "sheet-video" to { _ ->
            PlatformSheet(foundVideo, onDismiss = {}, onRetry = {}, onRetryWithSignIn = {}, onChooseWithSubtitles = { _, _ -> })
        },
        "sheet-page" to { _ ->
            fun media(url: String, title: String, kind: MediaKind, picture: String?) = RankedMedia(
                DetectedMedia(url = url, pageUrl = "https://example-news.com/flats", mimeType = null, source = DetectionSource.XHR_FETCH),
                kind, title, "example-news.com · 12.4 MB", picture, durationSeconds = null, videoHeight = null, isLikelyAd = false, score = 1,
            )
            DetectedMediaSheet(
                MediaSheetModel(
                    media("https://example-news.com/1.mp4", "Evening over the salt flats", MediaKind.VIDEO, tasks[3].thumbnailUrl),
                    listOf(media("https://example-news.com/2.m3u8", "The flats from the air", MediaKind.STREAM, tasks[1].thumbnailUrl)), emptyList(), 0,
                ),
                onDismiss = {}, onDownload = {},
            )
        },
    )

    private val foundVideo by lazy {
        val match = PlatformMatcher.match("https://www.youtube.com/watch?v=dQw4w9WgXcQ")!!
        fun choice(label: String, megabytes: Long, quality: Int?) = PlatformChoice(
            label = label, detail = "MP4 · $megabytes MB", quality = quality,
            file = PlatformFormatFixtures.format(id = label, ext = "mp4", width = 1, height = quality, size = megabytes * 1_000_000),
            audioToMerge = null, isAudioOnly = quality == null,
        )
        LinkState.Found(
            match = match,
            media = PlatformMedia(
                id = "1", title = "Walking the ridge at dusk", author = "Hill Diaries", durationSeconds = 754.0, thumbnailUrl = tasks[0].thumbnailUrl,
                pageUrl = match.url, extractor = "Youtube", isLive = false, formats = emptyList(),
            ),
            choices = listOf(choice("1080p", 412, 1080), choice("720p", 190, 720), choice("480p", 96, 480), choice("Audio only", 12, null)),
        )
    }

    @Composable
    private fun Library(tasks: List<DownloadTask>, grid: Boolean) = DownloadsContent(
        tasks = tasks, onPlace = {}, grid = grid, onGridChange = {}, files = null, actions = DownloadActions(),
        menu = DownloadsMenu(onOpenSettings = {}),
    )

    @OptIn(DelicateCoilApi::class)
    private fun showPictures() {
        // The thumbnails are at hand and shown at once, on whatever thread asks: nothing to wait for before drawing
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(RuntimeEnvironment.getApplication())
                .coroutineContext(Dispatchers.Unconfined)
                .components {
                    add(
                        Interceptor { chain ->
                            val picture = pictures[chain.request.data.toString()]
                            if (picture == null) ErrorResult(null, chain.request, IOException("No such picture"))
                            else SuccessResult(picture.asImage(), chain.request)
                        },
                    )
                }
                .build(),
        )
    }

    /**
     * A video's picture on its way back from the player to its card, a frame at a time: `back-<screen>-<ms>.png`. The
     * player is a stand-in of its picture's size and place, with the real poster.
     */
    @OptIn(ExperimentalSharedTransitionApi::class)
    @Test
    fun `going back from the player, drawn`() {
        assumeTrue("Set CHAYA_SCREENS to a folder to draw the screens", out != null)
        showPictures()
        val cards = listOf<Pair<String, @Composable () -> Unit>>(
            "home" to { Home(tasks) },
            "grid" to { Library(tasks, grid = true) },
            "list" to { Library(tasks, grid = false) },
        )
        var screen by mutableStateOf(cards.first())
        lateinit var navigator: NavHostController
        composeRule.setContent {
            ChayaTheme(darkTheme = false) {
                key(screen.first) {
                    CoverFlights {
                        val scope = this
                        val nav = rememberNavController().also { navigator = it }
                        NavHost(
                            nav,
                            startDestination = "cards",
                            enterTransition = { chayaNavEnterTransition(reducedMotion = false, toPlayer = true) },
                            exitTransition = { chayaNavExitTransition() },
                            popEnterTransition = { chayaNavPopEnterTransition },
                            popExitTransition = { chayaNavExitTransition() },
                        ) {
                            composable("cards") { scope.CoversOf("cards", this) { screen.second() } }
                            composable("player") {
                                scope.CoversOf("cards", this) {
                                    Column(Modifier.fillMaxSize().background(PlayerBackdrop).padding(top = 60.dp, start = PageMargin, end = PageMargin)) {
                                        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(18.dp))) {
                                            PlayerPoster(tasks[0], null, started = true, Modifier.matchParentSize())
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        out!!.mkdirs()
        cards.forEach { shown ->
            composeRule.mainClock.autoAdvance = true
            screen = shown
            draw(File(out, "back-${shown.first}-end.png"), layers = true)
            composeRule.runOnUiThread { navigator.navigate("player") }
            draw(File(out, "back-${shown.first}-start.png"), layers = true)
            composeRule.mainClock.autoAdvance = false
            composeRule.runOnUiThread { navigator.popBackStack() }
            Snapshot.sendApplyNotifications()
            repeat(9) { frame ->
                repeat(3) { composeRule.mainClock.advanceTimeByFrame() }
                draw(File(out, "back-${shown.first}-${(frame + 1) * 48}.png"), settle = false, layers = true)
            }
        }
    }

    /** Home's deck turning under a finger, and a video just saved coming out of the suns onto it, frame by frame. */
    @Test
    fun `Home's cards on their way, drawn`() {
        assumeTrue("Set CHAYA_SCREENS to a folder to draw the screens", out != null)
        showPictures()
        var saved by mutableStateOf(tasks.drop(1))
        composeRule.setContent { ChayaTheme(darkTheme = false) { Home(saved) } }
        out!!.mkdirs()
        draw(File(out, "deck-rest.png"), layers = true)
        val card = composeRule.onNode(hasContentDescription(" of ", substring = true))
        card.performTouchInput {
            down(center)
            repeat(5) { moveBy(Offset(-width * 0.1f, 0f), delayMillis = 32) }
        }
        draw(File(out, "deck-turning.png"), layers = true)
        card.performTouchInput {
            moveBy(Offset(width * 0.5f, 0f), delayMillis = 400)
            up()
        }
        draw(File(out, "deck-back.png"), layers = true)
        composeRule.mainClock.autoAdvance = false
        saved = tasks
        Snapshot.sendApplyNotifications()
        repeat(9) { frame ->
            repeat(4) { composeRule.mainClock.advanceTimeByFrame() }
            draw(File(out, "deck-landing-${(frame + 1) * 64}.png"), settle = false, layers = true)
        }
    }

    @Test
    fun `every screen, drawn`() {
        assumeTrue("Set CHAYA_SCREENS to a folder to draw the screens", out != null)
        showPictures()
        var shown by mutableStateOf(screens.first() to looks.first())
        composeRule.setContent {
            val (screen, look) = shown
            key(screen.first, look) {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, look.fontScale)) {
                    ChayaTheme(darkTheme = look.dark) { Box(Modifier.width(look.width.dp)) { screen.second(look) } }
                }
            }
        }
        out!!.mkdirs()
        screens.forEach { screen ->
            // A sheet's own window takes the phone's text size and width, not a look's
            looks.filterNot { screen.first.startsWith("sheet") && it.fontScale > 1f }.forEach { look ->
                shown = screen to look
                composeRule.waitForIdle()
                if (screen.first == "home-end") repeat(tasks.size) {
                    composeRule.onNode(hasContentDescription(" of ", substring = true)).performTouchInput { swipeLeft() }
                    composeRule.waitForIdle()
                }
                if (screen.first.startsWith("sheet-home")) {
                    composeRule.onNode(hasContentDescription("saving", substring = true)).performClick()
                }
                if (screen.first == "library-closest") {
                    composeRule.onNodeWithContentDescription("Search downloads").performClick()
                    composeRule.onNode(hasSetTextAction()).performTextInput("evning flats")
                }
                draw(File(out, "${screen.first}-${look.name}.png"))
            }
        }
    }

    private fun draw(file: File, settle: Boolean = true, layers: Boolean = false) {
        // The pictures load off the main thread
        if (settle) repeat(12) {
            Thread.sleep(40)
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.waitForIdle()
        }
        // What is on its way between screens is drawn on layers, which only the phone's own renderer draws
        if (layers) return file.outputStream().use { drawnByRenderer().compress(Bitmap.CompressFormat.PNG, 100, it) }
        // A sheet is a window of its own over the screen
        val views = composeRule.onAllNodes(isRoot()).fetchSemanticsNodes().map { (it.root as ViewRootForTest).view }.sortedByDescending { it.height }
        val bitmap = Bitmap.createBitmap(views.first().width, views.first().height, Bitmap.Config.ARGB_8888)
        composeRule.runOnUiThread { views.forEach { it.draw(Canvas(bitmap)) } }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun drawnByRenderer(): Bitmap {
        val view = (composeRule.onRoot().fetchSemanticsNode().root as ViewRootForTest).view
        ImageReader.newInstance(view.width, view.height, PixelFormat.RGBA_8888, 1, HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_CPU_READ_OFTEN).use { reader ->
            val renderer = HardwareRenderer()
            composeRule.runOnUiThread {
                val node = RenderNode("screen").apply { setPosition(0, 0, view.width, view.height) }
                view.draw(node.beginRecording())
                node.endRecording()
                renderer.setSurface(reader.surface)
                renderer.setContentRoot(node)
                renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
            }
            reader.acquireNextImage().use { image ->
                val plane = image.planes[0]
                val wide = plane.rowStride / plane.pixelStride
                return Bitmap.createBitmap(wide, view.height, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(plane.buffer) }
                    .also { renderer.destroy() }
            }
        }
    }
}
