package com.chaya.app.history

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.room.Room
import com.chaya.app.database.BookmarkEntity
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.database.HistoryEntity
import com.chaya.app.ui.theme.ChayaTheme
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The History and Bookmarks screens: pages by day, search, delete one, clear a span, the switch, bookmarks. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HistoryScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val utc = ZoneOffset.UTC
    private val now = Instant.parse("2026-10-10T12:00:00Z").toEpochMilli()
    private fun at(time: String) = Instant.parse(time).toEpochMilli()

    private val rows = listOf(
        HistoryEntity("https://news.example/launch", "Launch story", at("2026-10-10T09:00:00Z"), 1),
        HistoryEntity("https://weather.example/", "Weather today", at("2026-10-10T11:00:00Z"), 3),
        HistoryEntity("https://www.recipes.example/soup", "", at("2026-10-09T20:00:00Z"), 1),
    )

    private val events = mutableListOf<String>()

    private fun showHistory(recording: Boolean = true) {
        composeRule.setContent {
            HistoryContent(
                rows = rows,
                recording = recording,
                onRecordingChange = { events += "recording $it" },
                onOpen = { events += "open $it" },
                onDelete = { events += "delete $it" },
                onClear = { events += "clear $it" },
                onNavigateBack = { events += "back" },
                now = now,
                zone = utc,
            )
        }
    }

    @Test
    fun `pages are grouped under today and yesterday, and tapping one opens it`() {
        showHistory()

        composeRule.onNodeWithText("Today").assertExists()
        composeRule.onNodeWithText("Weather today").performClick()
        // The test window is small, so scroll down to the rest
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Yesterday"))
        composeRule.onNodeWithText("Yesterday").assertExists()
        // A page without a title goes by its site
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("recipes.example"))
        composeRule.onNodeWithText("recipes.example").assertExists()

        assertEquals(listOf("open https://weather.example/"), events)
    }

    @Test
    fun `search keeps the pages whose title or address match`() {
        showHistory()

        composeRule.onNode(hasSetTextAction()).performTextInput("weather")
        composeRule.onNodeWithText("Weather today").assertExists()
        composeRule.onAllNodesWithText("Launch story").assertCountEquals(0)
        composeRule.onAllNodesWithText("Yesterday").assertCountEquals(0)

        composeRule.onNode(hasSetTextAction()).performTextInput("zzz")
        composeRule.onNodeWithText("Nothing in history matches “weatherzzz”").assertExists()
    }

    @Test
    fun `the cross deletes one page`() {
        showHistory()

        composeRule.onNodeWithContentDescription("Delete Launch story from history").performClick()

        assertEquals(listOf("delete https://news.example/launch"), events)
    }

    @Test
    fun `clear history asks how far back, and cancel clears nothing`() {
        showHistory()

        composeRule.onNodeWithContentDescription("More").performClick()
        composeRule.onNodeWithText("Clear history").performClick()
        composeRule.onNodeWithText("Cancel").performClick()
        assertEquals(emptyList<String>(), events)

        composeRule.onNodeWithContentDescription("More").performClick()
        composeRule.onNodeWithText("Clear history").performClick()
        composeRule.onNodeWithText("Last day").performClick()
        composeRule.onNodeWithText("Clear").performClick()
        assertEquals(listOf("clear LAST_DAY"), events)
    }

    @Test
    fun `ClearDialog opened from HistoryContent exposes SelectableGroup semantics for all options`() {
        val inSelectableGroup = hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup))

        showHistory()
        composeRule.onNodeWithContentDescription("More").performClick()
        composeRule.onNodeWithText("Clear history").performClick()

        ClearRange.entries.forEach { option ->
            composeRule.onNodeWithText(option.label).assert(inSelectableGroup)
        }
    }

    @Test
    fun `ClearDialog composed directly exposes SelectableGroup semantics for all options`() {
        val inSelectableGroup = hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup))

        composeRule.setContent {
            ChayaTheme {
                ClearDialog(onClear = {}, onDismiss = {})
            }
        }

        ClearRange.entries.forEach { option ->
            composeRule.onNodeWithText(option.label).assert(inSelectableGroup)
        }
    }

    @Test
    fun `the switch turns saving history off`() {
        showHistory(recording = true)

        composeRule.onNodeWithText("Save history").performClick()

        assertEquals(listOf("recording false"), events)
    }

    @Test
    fun `with saving off the switch says so`() {
        showHistory(recording = false)

        composeRule.onNodeWithText("Off: pages you open are not kept").assertExists()
        composeRule.onNodeWithText("Save history").assertIsOff()
    }

    @Test
    fun `days further back are named by date, with the year when it is not this one`() {
        val days = historyByDay(
            rows + listOf(
                HistoryEntity("https://a.example/", "A", at("2026-10-01T08:00:00Z"), 1),
                HistoryEntity("https://b.example/", "B", at("2025-12-31T08:00:00Z"), 1),
            ),
            now,
            utc,
        )

        assertEquals(
            listOf("Today", "Yesterday", "Thursday, 1 October", "Wednesday, 31 December 2025"),
            days.map { it.first },
        )
        // Newest first within a day.
        assertEquals(listOf("Weather today", "Launch story"), days[0].second.map { it.title })
    }

    @Test
    fun `a misspelt search shows the nearest pages and says so, one spelt right does not`() {
        showHistory()

        composeRule.onNode(hasSetTextAction()).performTextInput("wether")
        composeRule.onNodeWithText("No exact match. These are the closest.").assertExists()
        composeRule.onNodeWithText("Weather today").assertExists()
        composeRule.onAllNodesWithText("Launch story").assertCountEquals(0)

        composeRule.onNode(hasSetTextAction()).performTextReplacement("today weather")
        composeRule.onNodeWithText("Weather today").assertExists()
        composeRule.onNodeWithText("No exact match. These are the closest.").assertDoesNotExist()
    }

    // ---- bookmarks ---- //

    private fun showBookmarks(bookmarks: List<BookmarkEntity>) {
        composeRule.setContent {
            BookmarksContent(
                rows = bookmarks,
                onOpen = { events += "open $it" },
                onRemove = { events += "remove $it" },
                onNavigateBack = { events += "back" },
            )
        }
    }

    @Test
    fun `with no bookmarks the screen says how to add one`() {
        showBookmarks(emptyList())

        composeRule.onNodeWithText("Tap the star beside a page's address to keep it here.").assertExists()
    }

    @Test
    fun `a bookmark opens when tapped and goes with its cross`() {
        showBookmarks(
            listOf(
                BookmarkEntity("https://news.example/", "Daily News", 2),
                BookmarkEntity("https://weather.example/", "Weather", 1),
            ),
        )

        composeRule.onNodeWithText("Daily News").performClick()
        composeRule.onNodeWithContentDescription("Remove Weather from bookmarks").performClick()

        assertEquals(listOf("open https://news.example/", "remove https://weather.example/"), events)
    }

    @Test
    fun `a misspelt search shows the nearest bookmarks and says so`() {
        showBookmarks(
            listOf(
                BookmarkEntity("https://news.example/", "Daily News", 2),
                BookmarkEntity("https://weather.example/", "Weather", 1),
            ),
        )

        composeRule.onNode(hasSetTextAction()).performTextInput("daliy")

        composeRule.onNodeWithText("No exact match. These are the closest.").assertExists()
        composeRule.onNodeWithText("Daily News").assertExists()
        composeRule.onAllNodesWithText("Weather").assertCountEquals(0)
    }

    @Test
    fun `search keeps the bookmarks that match`() {
        showBookmarks(
            listOf(
                BookmarkEntity("https://news.example/", "Daily News", 2),
                BookmarkEntity("https://weather.example/", "Weather", 1),
            ),
        )

        composeRule.onNode(hasSetTextAction()).performTextInput("news")

        composeRule.onNodeWithText("Daily News").assertExists()
        composeRule.onAllNodesWithText("Weather").assertCountEquals(0)
    }

    @Test
    fun `historyByDay produces identical grouping for already-descending and unsorted rows`() {
        val extra = rows + listOf(
            HistoryEntity("https://a.example/", "A", at("2026-10-01T08:00:00Z"), 1),
            HistoryEntity("https://b.example/", "B", at("2025-12-31T08:00:00Z"), 1),
        )
        val sortedDesc = extra.sortedByDescending { it.visitedAt }

        assertEquals(historyByDay(extra, now, utc), historyByDay(sortedDesc, now, utc))
    }

    @Test
    fun `HistoryScreen loads incremental windows and merges day headers across page boundaries`() {
        val context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java).allowMainThreadQueries().build()
        val prefs = context.getSharedPreferences("history-screen-window-test", Context.MODE_PRIVATE)
            .apply { edit().clear().commit() }
        val record = BrowsingRecord(db.historyDao(), db.bookmarkDao(), prefs, clock = { now })

        try {
            runBlocking {
                // 20 rows from Today (spanning across page 1 of 15 and page 2 of 30) and 5 rows from Yesterday.
                for (i in 0 until 20) {
                    db.historyDao().recordVisit(
                        url = "https://today-$i.example/",
                        title = "Today Page $i",
                        at = now - i * 60_000L,
                    )
                }
                val yesterdayBase = at("2026-10-09T20:00:00Z")
                for (i in 0 until 5) {
                    db.historyDao().recordVisit(
                        url = "https://yesterday-$i.example/",
                        title = "Yesterday Page $i",
                        at = yesterdayBase - i * 60_000L,
                    )
                }
            }

            composeRule.setContent {
                HistoryScreen(
                    record = record,
                    onNavigateBack = {},
                    onOpen = { events += "open $it" },
                    now = now,
                    zone = utc,
                    pageSize = 15,
                    searchDebounceMillis = 0L,
                )
            }

            composeRule.waitUntil(timeoutMillis = 5_000) {
                composeRule.onAllNodesWithText("Today Page 0").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("Today").assertExists()
            // Initial window (15 rows) holds only Today items; Yesterday is beyond page 1.
            composeRule.onAllNodesWithText("Yesterday").assertCountEquals(0)

            // Scroll toward the end of the first window to trigger loading the second window.
            composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Today Page 14"))
            composeRule.waitUntil(timeoutMillis = 5_000) {
                runCatching {
                    composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Yesterday"))
                    true
                }.getOrDefault(false)
            }
            composeRule.onNodeWithText("Yesterday").assertExists()
            composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Yesterday Page 4"))
            composeRule.onNodeWithText("Yesterday Page 4").assertExists()
            // Scroll back to top and confirm Today header was merged (only one "Today" header).
            composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Today"))
            composeRule.onAllNodesWithText("Today").assertCountEquals(1)

            // Search queries SQLite for matching rows beyond the initial window.
            composeRule.onNode(hasScrollAction()).performScrollToNode(hasSetTextAction())
            composeRule.onNode(hasSetTextAction()).performTextInput("yesterday-4")
            composeRule.waitUntil(timeoutMillis = 5_000) {
                composeRule.onAllNodesWithText("Yesterday Page 4").fetchSemanticsNodes().isNotEmpty() &&
                    composeRule.onAllNodesWithText("Today Page 0").fetchSemanticsNodes().isEmpty()
            }
            composeRule.onNodeWithText("Yesterday Page 4").assertExists()
            composeRule.onAllNodesWithText("Today Page 0").assertCountEquals(0)
        } finally {
            db.close()
        }
    }
}

/**
 * Verifies [ClearDialog] groups its radio options with [SemanticsProperties.SelectableGroup] and scrolls vertically
 * at 200% font scale in compact landscape dimensions, both when composed directly and when opened from [HistoryContent].
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w640dp-h360dp-land")
class ClearDialogScrollBehaviorTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val inSelectableGroup = hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup))

    private fun setAtLargeFontScale(content: @Composable () -> Unit) {
        composeRule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = base.density, fontScale = 2f),
            ) {
                ChayaTheme {
                    content()
                }
            }
        }
    }

    @Test
    fun `ClearDialog composed directly scrolls vertically to all options at 200 percent font scale`() {
        val cleared = mutableListOf<ClearRange>()
        setAtLargeFontScale {
            ClearDialog(onClear = { cleared += it }, onDismiss = {})
        }

        ClearRange.entries.forEach { option ->
            composeRule.onNodeWithText(option.label).assert(inSelectableGroup)
        }

        val lastOption = ClearRange.entries.last()
        composeRule.onNodeWithText(lastOption.label)
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule.onNodeWithText("Clear").performClick()

        assertEquals(listOf(lastOption), cleared)
    }

    @Test
    fun `ClearDialog opened from HistoryContent scrolls vertically to all options at 200 percent font scale`() {
        val cleared = mutableListOf<ClearRange>()
        setAtLargeFontScale {
            HistoryContent(
                rows = emptyList(),
                recording = true,
                onRecordingChange = {},
                onOpen = {},
                onDelete = {},
                onClear = { cleared += it },
                onNavigateBack = {},
                now = Instant.parse("2026-10-10T12:00:00Z").toEpochMilli(),
                zone = ZoneOffset.UTC,
            )
        }

        composeRule.onNodeWithContentDescription("More").performClick()
        composeRule.onNodeWithText("Clear history").performClick()

        ClearRange.entries.forEach { option ->
            composeRule.onNodeWithText(option.label).assert(inSelectableGroup)
        }

        val lastOption = ClearRange.entries.last()
        composeRule.onNodeWithText(lastOption.label)
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule.onNodeWithText("Clear").performClick()

        assertEquals(listOf(lastOption), cleared)
    }
}
