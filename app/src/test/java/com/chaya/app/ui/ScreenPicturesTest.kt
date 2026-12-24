package com.chaya.app.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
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
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.downloads.DownloadActions
import com.chaya.app.downloads.DownloadsContent
import com.chaya.app.downloads.DownloadsMenu
import com.chaya.app.history.HistoryContent
import com.chaya.app.home.HomeContent
import com.chaya.app.home.HomeShelf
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
import com.chaya.app.ui.player.Watched
import com.chaya.app.ui.theme.ChayaTheme
import com.chaya.app.ui.theme.PageMargin
import com.chaya.app.ui.theme.ThemeMode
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

    private val screens: List<Pair<String, @Composable (Look) -> Unit>> = listOf(
        "home-first" to { _ -> HomeContent(HomeShelf(null, emptyList(), null), files = null, onPlace = {}, onPlay = {}) },
        "home" to { _ -> HomeContent(HomeShelf.of(tasks), files = null, onPlace = {}, onPlay = {}) },
        "home-continue" to { _ ->
            HomeContent(
                HomeShelf.of(tasks + saving).let { it.copy(hero = tasks[2], heroWatched = Watched(20_000, 90_000, 0)) },
                files = null, onPlace = {}, onPlay = {},
            )
        },
        "library-grid" to { _ -> Library(tasks, grid = true) },
        "library-list" to { _ -> Library(tasks + saving, grid = false) },
        "settings" to { look ->
            SettingsContent(
                if (look.dark) ThemeMode.DARK else ThemeMode.LIGHT, SnackbarHostState(), onNavigateBack = {}, onAppearance = {},
                onAiModel = {}, onSpeechModels = {}, onDiagnostics = {},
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
    @Test
    fun `every screen, drawn`() {
        assumeTrue("Set CHAYA_SCREENS to a folder to draw the screens", out != null)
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
                draw(File(out, "${screen.first}-${look.name}.png"))
            }
        }
    }

    private fun draw(file: File) {
        // The pictures load off the main thread
        repeat(12) {
            Thread.sleep(40)
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.waitForIdle()
        }
        // A sheet is a window of its own over the screen
        val views = composeRule.onAllNodes(isRoot()).fetchSemanticsNodes().map { (it.root as ViewRootForTest).view }.sortedByDescending { it.height }
        val bitmap = Bitmap.createBitmap(views.first().width, views.first().height, Bitmap.Config.ARGB_8888)
        composeRule.runOnUiThread { views.forEach { it.draw(Canvas(bitmap)) } }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
