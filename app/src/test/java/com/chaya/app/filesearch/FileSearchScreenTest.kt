package com.chaya.app.filesearch

import android.Manifest
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import com.chaya.app.ChayaApplication
import com.chaya.app.browser.AddressBar
import com.chaya.app.browser.isWords
import com.chaya.app.download.DownloadTask
import com.chaya.app.platform.ItemKind
import com.chaya.app.platform.LinkFinder
import com.chaya.app.platform.LinkState
import com.chaya.app.platform.PlatformException
import com.chaya.app.platform.PlatformFormat
import com.chaya.app.platform.PlatformFormatFixtures
import com.chaya.app.platform.PlatformLinks
import com.chaya.app.platform.PlatformMedia
import com.chaya.app.platform.PostItem
import com.chaya.app.ui.theme.ChayaTheme
import com.chaya.app.ui.theme.PageMargin
import androidx.lifecycle.SavedStateHandle
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.NullRequestDataException
import com.chaya.app.download.LocalHttpsTestHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The Find files screen, and the way to it from the address bar. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
class FileSearchScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val events = mutableListOf<String>()

    private val film = FoundFile(
        name = "Big.Buck.Bunny.mkv", url = "http://example.org/v/Big.Buck.Bunny.mkv", source = FileSource.ODCRAWLER,
        kind = SearchKind.VIDEO, score = 90, host = "example.org", sizeBytes = 892862006, folder = "http://example.org/v/",
    )
    private val video = FoundFile(
        name = "Big Buck Bunny on YouTube", url = "https://www.youtube.com/watch?v=1", source = FileSource.SITES,
        kind = SearchKind.VIDEO, score = 80, foundAs = FoundAs.VIDEO_PAGE, host = "youtube.com", title = "Blender",
    )

    private fun run(vararg answers: Pair<FileSource, SourceAnswer>, kind: SearchKind? = null) =
        FileSearchRun(1, FileQuery("big buck buny", kind), FileSource.entries.associateWith { SourceAnswer.Found(emptyList()) } + answers)

    private fun show(run: FileSearchRun?, saved: Set<String> = emptySet(), hasSites: Boolean = false) = composeRule.setContent {
        ChayaTheme {
            FileSearchContent(
                initial = run?.query ?: FileQuery(""),
                run = run,
                hasSites = hasSites,
                saved = saved,
                onSearch = {
                    events += listOfNotNull("search ${it.words} ${it.kind?.id}", "newest".takeIf { _ -> it.newest }, "mine".takeIf { _ -> it.onlyMine })
                        .joinToString(" ")
                },
                onTryAgain = { events += "again" },
                onSave = { events += "save ${it.name}" },
                onOpenPage = { events += "page $it" },
                onLookUp = { events += "look up $it" },
                onTorrent = { events += "torrent ${it.url}" },
                onManageSites = { events += "sites" },
                onNavigateBack = {},
            )
        }
    }

    @Test
    fun `words typed are searched for, of the kind chosen`() {
        show(null)
        composeRule.onNodeWithText("Documents").performScrollTo().performClick()
        composeRule.onNode(hasSetTextAction()).performTextInput("moby dick")
        composeRule.onNode(hasSetTextAction()).performImeAction()
        assertEquals(listOf("search moby dick document"), events)
    }

    @Test
    fun `another kind searches again at once, and tapped twice every kind`() {
        show(run())
        composeRule.onNodeWithText("Audio").performScrollTo().performClick()
        composeRule.onNodeWithText("Audio").performScrollTo().performClick()
        assertEquals(listOf("search big buck buny audio", "search big buck buny null"), events)
    }

    @Test
    fun `the newest, and only the person's sites, are searched for again at once`() {
        show(run(), hasSites = true)
        composeRule.onNodeWithText("Newest first").performClick()
        composeRule.onNodeWithText("Only your sites").performClick()
        composeRule.onNodeWithText("Newest first").performClick()
        composeRule.onNodeWithContentDescription("Your sites").performClick()
        assertEquals(
            listOf("search big buck buny null newest", "search big buck buny null newest mine", "search big buck buny null mine", "sites"),
            events,
        )
    }

    @Test
    fun `without sites of the person's own there is nothing to search only`() {
        show(run())
        composeRule.onNodeWithText("Only your sites").assertDoesNotExist()
    }

    @Test
    fun `a page opens in the browser or is read for what to save, and a torrent is saved until it is in the Library`() {
        val page = film.copy(name = "A story", url = "https://a.example/story", source = FileSource.MINE, foundAs = FoundAs.PAGE)
        val torrent = film.copy(name = "Ubuntu", url = "magnet:?xt=urn:btih:aa", source = FileSource.TORRENTS, foundAs = FoundAs.TORRENT, seeds = 4)
        val here = torrent.copy(name = "Debian", url = "magnet:?dn=Debian&xt=urn:btih:BB")
        val saved = savedAddresses(listOf(DownloadTask(id = 1, url = "magnet:?xt=urn:btih:bb&tr=x", pageUrl = null, fileName = "Debian", mimeType = null)))
        show(run(FileSource.MINE to SourceAnswer.Found(listOf(page)), FileSource.TORRENTS to SourceAnswer.Found(listOf(torrent, here))), saved)
        composeRule.onNodeWithText("A story").performClick()
        composeRule.onNodeWithContentDescription("Save A story").performClick()
        composeRule.onNodeWithContentDescription("Save Ubuntu").performClick()
        composeRule.onNodeWithText("Ubuntu").performClick()
        composeRule.onNodeWithContentDescription("Debian is in the Library").assertIsNotEnabled()
        composeRule.onNodeWithText("Debian").performClick()
        assertEquals(listOf("page https://a.example/story", "look up https://a.example/story", "torrent ${torrent.url}", "torrent ${torrent.url}"), events)
    }

    /** The screen over a finder of its own, with one of the person's pages looked up. */
    private fun showLookedUp(answer: () -> PlatformMedia): FileSearchViewModel {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val finder = object : LinkFinder {
            override suspend fun find(url: String, cookieFile: File?) = throw PlatformException(PlatformException.Kind.UNSUPPORTED)
            override suspend fun findOnPage(url: String, cookieFile: File?) = answer()
        }
        val links = PlatformLinks(CoroutineScope(Dispatchers.Unconfined), finder, readsPages = true)
        val viewModel = FileSearchViewModel(app, links = links)
        composeRule.setContent {
            ChayaTheme {
                FileSearchScreen("", onNavigateBack = {}, onOpenPage = { events += "page $it" }, onOpenAiModel = {}, viewModel = viewModel)
            }
        }
        viewModel.lookUp("https://a.example/story")
        composeRule.waitForIdle()
        return viewModel
    }

    private fun pageWith(items: List<PostItem> = emptyList(), formats: List<PlatformFormat> = emptyList()) = PlatformMedia(
        id = null, title = "A story", author = null, durationSeconds = null, thumbnailUrl = null, pageUrl = "https://a.example/story",
        extractor = "Generic", isLive = false, formats = formats, items = items,
    )

    private fun saved(): List<DownloadTask> {
        val manager = (RuntimeEnvironment.getApplication() as ChayaApplication).downloadManager
        composeRule.waitUntil(10_000) { manager.downloads.value.isNotEmpty() }
        return manager.downloads.value
    }

    @Test
    fun `a page's video is saved over the results, which stay`() {
        val viewModel = showLookedUp {
            pageWith(formats = listOf(PlatformFormatFixtures.format(id = "0", ext = "mp4", width = 1280, height = 720, url = "https://127.0.0.1:1/moon.mp4")))
        }
        composeRule.onNodeWithText("A story").assertExists()
        composeRule.onNode(hasText("Save 720p") and hasClickAction()).performClick()
        composeRule.waitForIdle()

        assertEquals(LinkState.Idle, viewModel.linkState.value)
        assertEquals("https://a.example/story", saved().single().pageUrl)
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun `a page's pictures are saved together, or the page is opened for the rest`() {
        val picture = PostItem("https://127.0.0.1:1/moon.jpg", kind = ItemKind.PICTURE, ext = "jpg", width = null, height = null)
        val viewModel = showLookedUp { pageWith(listOf(picture)) }
        composeRule.onNodeWithText("Open webpage").assertExists()
        assertTrue(viewModel.savePost(listOf(0)))
        assertEquals("https://127.0.0.1:1/moon.jpg", saved().single().url)
        assertEquals(LinkState.Idle, viewModel.linkState.value)
        assertFalse("What is closed is not saved again", viewModel.savePost(listOf(0)))
    }

    @Test
    fun `a page with nothing says so and offers to open it`() {
        val viewModel = showLookedUp { throw PlatformException(PlatformException.Kind.NOTHING_HERE) }
        composeRule.onNodeWithText("Nothing to save was found in this page", substring = true).assertExists()
        composeRule.onNodeWithText("Open webpage").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("page https://a.example/story"), events)
        assertEquals(LinkState.Idle, viewModel.linkState.value)
    }

    @Test
    fun `words from the address bar are looked for among every kind, whatever the last search was for`() {
        FileSearchViewModel(RuntimeEnvironment.getApplication()).search(FileQuery("moonlight sonata", SearchKind.AUDIO))
        val viewModel = FileSearchViewModel(RuntimeEnvironment.getApplication())
        composeRule.setContent {
            ChayaTheme {
                FileSearchScreen("big buck bunny", onNavigateBack = {}, onOpenPage = {}, onOpenAiModel = {}, viewModel = viewModel)
            }
        }
        composeRule.waitForIdle()

        assertEquals("big buck bunny" to null, viewModel.run.value?.query?.let { it.words to it.kind })
        composeRule.onNodeWithText("Audio").assertIsNotSelected()
    }

    @Test
    fun `the last search is shown again with its kind`() {
        FileSearchViewModel(RuntimeEnvironment.getApplication()).search(FileQuery("moonlight sonata", SearchKind.AUDIO))
        val viewModel = FileSearchViewModel(RuntimeEnvironment.getApplication())
        composeRule.setContent {
            ChayaTheme { FileSearchScreen("", onNavigateBack = {}, onOpenPage = {}, onOpenAiModel = {}, viewModel = viewModel) }
        }

        composeRule.onNodeWithText("Audio").assertIsSelected()
        composeRule.onNode(hasSetTextAction()).assertTextContains("moonlight sonata")
    }

    @Test
    fun `a site taken off the list is not searched again by the last search or by Try again`() {
        val app = RuntimeEnvironment.getApplication()
        val sites = MySites.from(app)
        sites.add("https://gone.example/")
        val first = FileSearchViewModel(app)
        first.search(FileQuery("moonlight sonata"))
        val address = sites.addresses.value.single()
        assertEquals(listOf(address), first.run.value?.query?.sites)
        sites.remove(address)

        val again = FileSearchViewModel(app)
        again.open("")
        assertEquals("moonlight sonata" to emptyList<String>(), again.run.value?.query?.let { it.words to it.sites })
    }

    @Test
    fun `a search is made again as it was asked after Android closed the app`() {
        val handle = SavedStateHandle()
        FileSearchViewModel(RuntimeEnvironment.getApplication(), handle).search(FileQuery("moonlight sonata", SearchKind.AUDIO, newest = true))

        val again = FileSearchViewModel(RuntimeEnvironment.getApplication(), handle)
        again.open("the words the screen was opened with")
        assertEquals(FileQuery("moonlight sonata", SearchKind.AUDIO, newest = true), again.run.value?.query)
    }

    @Test
    fun `a file is saved or its folder opened, a video's link is looked up`() {
        show(run(FileSource.ODCRAWLER to SourceAnswer.Found(listOf(film)), FileSource.SITES to SourceAnswer.Found(listOf(video))))
        composeRule.onNodeWithContentDescription("Save Big.Buck.Bunny.mkv").performClick()
        composeRule.onNodeWithText("Big.Buck.Bunny.mkv").performClick()
        composeRule.onNodeWithContentDescription("Save Big Buck Bunny on YouTube").performClick()
        composeRule.onNodeWithText("Big Buck Bunny on YouTube").performClick()
        assertEquals(
            listOf("save Big.Buck.Bunny.mkv", "page http://example.org/v/") + List(2) { "look up https://www.youtube.com/watch?v=1" },
            events,
        )
    }

    @Test
    fun `a file already in the Library is not saved twice`() {
        show(run(FileSource.ODCRAWLER to SourceAnswer.Found(listOf(film))), saved = setOf(film.url))
        composeRule.onNodeWithContentDescription("Big.Buck.Bunny.mkv is in the Library").assertIsNotEnabled()
    }

    @Test
    fun `which sources are still looked in is said, and which failed, with another try`() {
        show(run(FileSource.ARCHIVE to SourceAnswer.Looking, FileSource.EYEDEX to SourceAnswer.Failed(SearchProblem.NETWORK)))
        composeRule.onNodeWithText("Looking in Internet Archive…").assertExists()
        composeRule.onNodeWithText("Eyedex could not be reached.").assertExists()
        composeRule.onNodeWithText("Try again").performClick()
        assertEquals(listOf("again"), events)
    }

    @Test
    fun `nothing found says so and what may help`() {
        show(run())
        composeRule.onNodeWithText("No file named like “big buck buny” was found. Try fewer words.").assertExists()
    }

    @Test
    fun `the screen has one left edge`() {
        show(run(FileSource.EYEDEX to SourceAnswer.Failed(SearchProblem.NETWORK), kind = null))
        listOf("Newest first", "No file named like “big buck buny” was found. Try fewer words.", "Eyedex could not be reached.").forEach {
            assertEquals(it, PageMargin.value, composeRule.onNodeWithText(it).getUnclippedBoundsInRoot().left.value, 0.6f)
        }
    }

    @Test
    fun `the address bar offers to find files named like words, not like an address`() {
        assertTrue(isWords("big buck bunny") && isWords("bunny") && isWords("bunny.mp4 full"))
        assertFalse(isWords("") || isWords("example.org") || isWords("https://example.org/a b"))

        composeRule.setContent {
            ChayaTheme {
                AddressBar(
                    url = "", homeVisible = true, input = "big buck bunny", onInputChange = {}, onGo = {}, onPaste = {}, onReload = {},
                    onFindFiles = { events += "find $it" }, focusNow = true,
                )
            }
        }
        composeRule.onNodeWithText("Find files named “big buck bunny”").performClick()
        assertEquals(listOf("find big buck bunny"), events)
    }

    // --------------------------------------------------------------------- //
    // Large-text reflow in FileRow (1.5x and 2.0x on 360dp width)
    // --------------------------------------------------------------------- //

    @Test
    fun `FileRow reflows detail below Picture aligned with PageMargin at 1_5x and 2_0x font scale`() {
        assertLargeTextRowReflow(fontScale = 1.5f)
    }

    @Test
    fun `FileRow reflows detail below Picture without clipping or overflow at 2_0x font scale`() {
        assertLargeTextRowReflow(fontScale = 2.0f)
    }

    private fun assertLargeTextRowReflow(fontScale: Float) {
        val longFile = film.copy(
            name = "Big Buck Bunny Director Cut 4K Remastered Archival Edition.mkv",
            host = "files.archive.example.org",
            sizeBytes = 1_892_862_006,
        )
        composeRule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = fontScale)) {
                ChayaTheme {
                    FileSearchContent(
                        initial = FileQuery("big buck bunny"),
                        run = run(FileSource.ODCRAWLER to SourceAnswer.Found(listOf(longFile))),
                        hasSites = false,
                        saved = emptySet(),
                        onSearch = {},
                        onTryAgain = {},
                        onSave = {},
                        onOpenPage = {},
                        onLookUp = {},
                        onTorrent = {},
                        onManageSites = {},
                        onNavigateBack = {},
                    )
                }
            }
        }

        val rowBounds = composeRule.onNodeWithText(longFile.name).getUnclippedBoundsInRoot()
        val titleBounds = composeRule.onNodeWithText(longFile.name, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val detailBounds = composeRule.onNodeWithText(longFile.detail, useUnmergedTree = true).getUnclippedBoundsInRoot()

        // Detail starts on PageMargin (below the 104dp Picture, not indented beside it)
        assertEquals("Detail left edge at ${fontScale}x", PageMargin.value, detailBounds.left.value, 0.6f)
        // Detail stays within 360dp - PageMargin (no horizontal overflow)
        assertTrue(
            "Detail right edge (${detailBounds.right}) should stay within 360dp - PageMargin",
            detailBounds.right.value <= 360f - PageMargin.value + 0.6f,
        )
        // Detail sits below the 64dp Picture + 8dp top padding + 8dp spacer (= 80dp from row top) and below title
        assertTrue(
            "Detail top (${detailBounds.top}) should be below Picture bottom (${rowBounds.top.value + 72f}dp)",
            detailBounds.top.value >= rowBounds.top.value + 72f - 0.6f,
        )
        assertTrue(
            "Detail top (${detailBounds.top}) should be below title bottom (${titleBounds.bottom})",
            detailBounds.top.value >= titleBounds.bottom.value - 0.6f,
        )
        // Title and detail both render with positive dimensions inside the viewport
        assertTrue("Title width should be positive", titleBounds.right.value > titleBounds.left.value)
        assertTrue("Title height should be positive", titleBounds.bottom.value > titleBounds.top.value)
        assertTrue("Detail height should be positive", detailBounds.bottom.value > detailBounds.top.value)
        assertTrue(
            "Title right edge (${titleBounds.right}) should not overflow viewport",
            titleBounds.right.value <= 360f,
        )
    }

    // --------------------------------------------------------------------- //
    // Scrollable initial Said view (2.0x font scale and landscape height)
    // --------------------------------------------------------------------- //

    @Test
    fun `initial Said explanation has vertical scroll semantics and scrolls cleanly at 2_0x font scale`() {
        val viewModel = FileSearchViewModel(RuntimeEnvironment.getApplication())
        composeRule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2.0f)) {
                ChayaTheme {
                    FileSearchScreen(
                        words = "",
                        onNavigateBack = {},
                        onOpenPage = {},
                        onOpenAiModel = {},
                        viewModel = viewModel,
                    )
                }
            }
        }

        val verticalScroller = composeRule.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange),
        )
        verticalScroller.assertExists()
        val saidNode = composeRule.onNodeWithText("Type a file's name, spelled roughly.", substring = true)
        saidNode.assertIsDisplayed()
        assertEquals(PageMargin.value, saidNode.getUnclippedBoundsInRoot().left.value, 0.6f)

        verticalScroller.performTouchInput { swipeUp() }
        composeRule.waitForIdle()
        val afterBounds = saidNode.fetchSemanticsNode().boundsInRoot
        val scrollerBounds = verticalScroller.fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Scrolled Said bottom (${afterBounds.bottom}) should fit inside scroll viewport (${scrollerBounds.bottom})",
            afterBounds.bottom <= scrollerBounds.bottom + 1f,
        )
    }

    @Test
    @Config(sdk = [35], qualifiers = "w640dp-h360dp-land-xhdpi")
    fun `initial Said explanation scrolls to its final line in short landscape height at 2_0x font scale`() {
        composeRule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2.0f)) {
                ChayaTheme {
                    FileSearchContent(
                        initial = FileQuery(""),
                        run = null,
                        hasSites = false,
                        saved = emptySet(),
                        onSearch = {},
                        onTryAgain = {},
                        onSave = {},
                        onOpenPage = {},
                        onLookUp = {},
                        onTorrent = {},
                        onManageSites = {},
                        onNavigateBack = {},
                    )
                }
            }
        }

        val verticalScroller = composeRule.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange),
        )
        verticalScroller.assertExists()
        val range = verticalScroller.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue("Expected positive vertical scroll range in short landscape height (${range.maxValue()})", range.maxValue() > 0f)

        val saidNode = composeRule.onNodeWithText("Add sites of your own to search them too.", substring = true)
        verticalScroller.performTouchInput { swipeUp(); swipeUp() }
        composeRule.waitForIdle()
        saidNode.assertIsDisplayed()
        val afterRange = verticalScroller.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue("Expected scroll offset to advance after swiping up (${afterRange.value()})", afterRange.value() > 0f)
    }

    // --------------------------------------------------------------------- //
    // TalkBack semantics: Role.Button, saved torrent no-op, live regions
    // --------------------------------------------------------------------- //

    @Test
    fun `actionable FileRow items expose Role Button and saved torrent row exposes no click action`() {
        val isButton = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        val savedFile = film.copy(name = "Saved.Film.mkv", url = "http://example.org/v/Saved.Film.mkv")
        val page = film.copy(name = "Story page", url = "https://a.example/story", source = FileSource.MINE, foundAs = FoundAs.PAGE)
        val unsavedTorrent = film.copy(name = "Ubuntu ISO", url = "magnet:?xt=urn:btih:aa", source = FileSource.TORRENTS, foundAs = FoundAs.TORRENT, seeds = 4)
        val savedTorrent = unsavedTorrent.copy(name = "Debian ISO", url = "magnet:?dn=Debian&xt=urn:btih:BB")
        val saved = savedAddresses(
            listOf(
                DownloadTask(id = 1, url = savedFile.url, pageUrl = null, fileName = savedFile.name, mimeType = null),
                DownloadTask(id = 2, url = "magnet:?xt=urn:btih:bb&tr=x", pageUrl = null, fileName = "Debian", mimeType = null),
            ),
        )
        show(
            run(
                FileSource.ODCRAWLER to SourceAnswer.Found(listOf(film, savedFile)),
                FileSource.SITES to SourceAnswer.Found(listOf(video)),
                FileSource.MINE to SourceAnswer.Found(listOf(page)),
                FileSource.TORRENTS to SourceAnswer.Found(listOf(unsavedTorrent, savedTorrent)),
            ),
            saved = saved,
        )

        // Every actionable row exposes Role.Button and its expected click label
        listOf(
            film.name to "Open its folder",
            savedFile.name to "Open its folder",
            video.name to "See its qualities",
            page.name to "Open the page",
            unsavedTorrent.name to "Save it",
        ).forEach { (name, expectedLabel) ->
            val node = composeRule.onNodeWithText(name)
            node.assert(isButton)
            assertEquals(expectedLabel, node.fetchSemanticsNode().config.getOrNull(SemanticsActions.OnClick)?.label)
        }

        // Saved torrent row has no click action and no Role.Button (no dead "Save it" action)
        composeRule.onNodeWithText(savedTorrent.name).assertHasNoClickAction()
        assertEquals(null, composeRule.onNodeWithText(savedTorrent.name).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Role))
        composeRule.onNodeWithContentDescription("Debian ISO is in the Library").assertIsNotEnabled()
    }

    @Test
    fun `looking and empty states expose polite live regions and failed sources expose assertive live region`() {
        val isPolite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        val isAssertive = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Assertive)
        val hasNoLiveRegion = SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion)

        var currentRun by mutableStateOf(
            run(
                FileSource.ARCHIVE to SourceAnswer.Looking,
                FileSource.EYEDEX to SourceAnswer.Failed(SearchProblem.NETWORK),
            ),
        )
        composeRule.setContent {
            ChayaTheme {
                FileSearchContent(
                    initial = currentRun.query,
                    run = currentRun,
                    hasSites = false,
                    saved = emptySet(),
                    onSearch = {},
                    onTryAgain = {},
                    onSave = {},
                    onOpenPage = {},
                    onLookUp = {},
                    onTorrent = {},
                    onManageSites = {},
                    onNavigateBack = {},
                )
            }
        }

        composeRule.onNodeWithText("Looking in Internet Archive…").assert(isPolite)
        composeRule.onNodeWithText("Eyedex could not be reached.").assert(isAssertive)
        composeRule.onNodeWithText("Try again").assert(hasNoLiveRegion)

        // Transition to finished empty results -> "none" exposes polite live region
        composeRule.runOnUiThread { currentRun = run() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("No file named like “big buck buny” was found. Try fewer words.").assert(isPolite)
    }

    @Test
    fun `address bar and restored search entry paths expose live regions for active status`() {
        val isPolite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        val isAssertive = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Assertive)
        val app = RuntimeEnvironment.getApplication()
        val handle = SavedStateHandle()
        FileSearchViewModel(app, handle).search(FileQuery("moonlight sonata", SearchKind.AUDIO))

        // Restored search entry path
        val restored = FileSearchViewModel(app, handle)
        var addressBarMode by mutableStateOf(false)
        val fromBar = FileSearchViewModel(app)
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            ChayaTheme {
                if (!addressBarMode) {
                    FileSearchScreen("", onNavigateBack = {}, onOpenPage = {}, onOpenAiModel = {}, viewModel = restored)
                } else {
                    FileSearchScreen("big buck bunny", onNavigateBack = {}, onOpenPage = {}, onOpenAiModel = {}, viewModel = fromBar)
                }
            }
        }

        fun assertRunLiveRegions(viewModel: FileSearchViewModel) {
            composeRule.mainClock.advanceTimeByFrame()
            val current = checkNotNull(viewModel.run.value) { "Expected active FileSearchRun" }
            val looking = current.lookingWords
            val failed = current.failedWords
            assertTrue("Expected looking or failed status text to assert live region", looking != null || failed.isNotEmpty())
            if (looking != null) {
                composeRule.onNodeWithText(looking).assert(isPolite)
            }
            failed.forEach { message ->
                composeRule.onNodeWithText(message).assert(isAssertive)
            }
        }

        assertRunLiveRegions(restored)

        // Address-bar search entry path
        composeRule.runOnUiThread { addressBarMode = true }
        Snapshot.sendApplyNotifications()
        assertRunLiveRegions(fromBar)
    }

    // --------------------------------------------------------------------- //
    // Reduced motion: Results skips item placement animation when enabled
    // --------------------------------------------------------------------- //

    @Test
    fun `Results skips item placement animation under reduced motion`() {
        assertResultsItemReflow(reducedMotion = true)
    }

    @Test
    fun `Results animates item placement when reduced motion is off`() {
        assertResultsItemReflow(reducedMotion = false)
    }

    private fun assertResultsItemReflow(reducedMotion: Boolean) {
        val first = film.copy(name = "First file.mkv", url = "http://example.org/v/first.mkv", score = 95)
        val second = film.copy(name = "Second file.mkv", url = "http://example.org/v/second.mkv", score = 85)
        var currentRun by mutableStateOf(
            run(FileSource.ODCRAWLER to SourceAnswer.Found(listOf(first, second))),
        )
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            ChayaTheme(reducedMotion = reducedMotion) {
                FileSearchContent(
                    initial = currentRun.query,
                    run = currentRun,
                    hasSites = false,
                    saved = emptySet(),
                    onSearch = {},
                    onTryAgain = {},
                    onSave = {},
                    onOpenPage = {},
                    onLookUp = {},
                    onTorrent = {},
                    onManageSites = {},
                    onNavigateBack = {},
                )
            }
        }
        composeRule.mainClock.advanceTimeBy(500L)
        val initialTop = composeRule.onNodeWithText("Second file.mkv").fetchSemanticsNode().boundsInRoot.top

        composeRule.runOnUiThread {
            currentRun = run(FileSource.ODCRAWLER to SourceAnswer.Found(listOf(second)))
        }
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(32L)
        val midTop = composeRule.onNodeWithText("Second file.mkv").fetchSemanticsNode().boundsInRoot.top

        composeRule.mainClock.advanceTimeBy(600L)
        val settledTop = composeRule.onNodeWithText("Second file.mkv").fetchSemanticsNode().boundsInRoot.top

        assertTrue("Expected Second file.mkv to move upward ($initialTop -> $settledTop)", initialTop > settledTop + 20f)
        if (reducedMotion) {
            assertEquals("Expected no item placement animation under reduced motion", settledTop, midTop, 0.5f)
        } else {
            assertTrue(
                "Expected item placement animation when reduced motion is off (mid=$midTop, settled=$settledTop)",
                midTop > settledTop + 5f,
            )
        }
    }

    // --------------------------------------------------------------------- //
    // Isolated Find files thumbnail loader in Picture
    // --------------------------------------------------------------------- //

    @Test
    fun `Picture uses its own dedicated ImageLoader rather than default Coil SingletonImageLoader`() {
        val app = RuntimeEnvironment.getApplication()
        assertNotSame(
            "Find files thumbnails must not share Coil's default SingletonImageLoader",
            SingletonImageLoader.get(app),
            SearchThumbnailLoader.forContext(app),
        )
    }

    @Test
    fun `Picture blocks local HTTPS and cleartext HTTP thumbnails and keeps the row visible`() {
        val app = RuntimeEnvironment.getApplication()
        val httpsServer = MockWebServer().apply {
            useHttps(LocalHttpsTestHelper.serverSocketFactory, false)
            start()
        }
        val httpServer = MockWebServer().apply { start() }
        try {
            httpsServer.enqueue(MockResponse().setResponseCode(200).setBody("local-https-thumb"))
            httpServer.enqueue(MockResponse().setResponseCode(200).setBody("local-http-thumb"))

            val localHttpsUrl = httpsServer.url("/thumb.png").toString()
            val cleartextUrl = httpServer.url("/thumb.png").toString()

            // Deterministic end-to-end Coil ImageLoader check: both URLs must fail closed before reaching MockWebServer.
            val loader = SearchThumbnailLoader.forContext(app)
            val httpsResult = runBlocking {
                loader.execute(ImageRequest.Builder(app).data(localHttpsUrl).build())
            }
            val httpResult = runBlocking {
                loader.execute(ImageRequest.Builder(app).data(cleartextUrl).build())
            }
            assertTrue("Loopback HTTPS thumbnail must fail closed", httpsResult is ErrorResult)
            assertTrue("Cleartext HTTP thumbnail must fail closed", httpResult is ErrorResult)

            val localHttpsFile = film.copy(
                name = "LocalHttps.mp4",
                url = "https://example.org/local-https.mp4",
                thumbnailUrl = localHttpsUrl,
            )
            val cleartextFile = film.copy(
                name = "Cleartext.mp4",
                url = "https://example.org/cleartext.mp4",
                thumbnailUrl = cleartextUrl,
            )

            show(run(FileSource.ODCRAWLER to SourceAnswer.Found(listOf(localHttpsFile, cleartextFile))))
            composeRule.waitForIdle()

            composeRule.onNodeWithText("LocalHttps.mp4").assertIsDisplayed()
            composeRule.onNodeWithText("Cleartext.mp4").assertIsDisplayed()
            assertEquals("Loopback HTTPS thumbnail must not reach server", 0, httpsServer.requestCount)
            assertEquals("Cleartext HTTP thumbnail must not reach server", 0, httpServer.requestCount)
        } finally {
            httpsServer.shutdown()
            httpServer.shutdown()
        }
    }

    @Test
    fun `Picture routes HTTPS thumbnails through LocalSearchThumbnailImageLoader when provided`() {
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

        val withThumb = film.copy(
            name = "PublicThumb.mp4",
            url = "https://example.org/public.mp4",
            thumbnailUrl = "https://cdn.example/poster.jpg",
        )
        val withHttpThumb = film.copy(
            name = "HttpThumb.mp4",
            url = "https://example.org/http.mp4",
            thumbnailUrl = "http://cdn.example/poster.jpg",
        )

        composeRule.setContent {
            CompositionLocalProvider(LocalSearchThumbnailImageLoader provides spyLoader) {
                ChayaTheme {
                    FileSearchContent(
                        initial = FileQuery("thumb"),
                        run = run(FileSource.ODCRAWLER to SourceAnswer.Found(listOf(withThumb, withHttpThumb))),
                        hasSites = false,
                        saved = emptySet(),
                        onSearch = {},
                        onTryAgain = {},
                        onSave = {},
                        onOpenPage = {},
                        onLookUp = {},
                        onTorrent = {},
                        onManageSites = {},
                        onNavigateBack = {},
                    )
                }
            }
        }
        composeRule.waitUntil(5_000) { "https://cdn.example/poster.jpg" in seenModels }
        assertTrue(seenModels.contains("https://cdn.example/poster.jpg"))
        assertFalse("Non-HTTPS thumbnail URL must not even be handed to Coil", seenModels.contains("http://cdn.example/poster.jpg"))
        composeRule.onNodeWithText("PublicThumb.mp4").assertIsDisplayed()
        composeRule.onNodeWithText("HttpThumb.mp4").assertIsDisplayed()
    }
}
