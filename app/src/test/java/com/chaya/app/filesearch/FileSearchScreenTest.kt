package com.chaya.app.filesearch

import android.Manifest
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
