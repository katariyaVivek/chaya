package com.chaya.app.browser

import androidx.compose.runtime.saveable.SaverScope
import org.junit.Assert.assertEquals
import org.junit.Test

/** What Back does in the browser: back along the way the person came, and Home only when that is where it began. */
class BackStepTest {

    private val startPage = BrowserUiState(navigationGeneration = 4)
    private val firstPage = BrowserUiState(navigationGeneration = 5, url = "https://news.example/", homeVisible = false)
    private val laterPage = firstPage.copy(canGoBack = true)

    private fun step(
        page: BrowserUiState,
        from: TabFrom = TabFrom.START,
        openerOpen: Boolean = false,
        results: FromResults? = null,
    ) = BackStep.of(tabId = 7, page = page, from = from, openerOpen = openerOpen, results = results)

    @Test
    fun `a page with history goes back in it, however its tab was opened`() {
        for (from in TabFrom.entries) {
            assertEquals("$from", BackStep.PAGE, step(laterPage, from, openerOpen = true))
        }
        assertEquals(BackStep.PAGE, step(laterPage, TabFrom.OUTSIDE, results = FromResults.Page(7)))
    }

    @Test
    fun `a tab's first page goes back to the start page it was opened from, and only that leaves`() {
        assertEquals(BackStep.START_PAGE, step(firstPage))
        assertEquals(BackStep.LEAVE, step(startPage))
    }

    @Test
    fun `a tab a page opened goes back to that page, and to the start page once that tab is closed`() {
        assertEquals(BackStep.OPENER, step(firstPage, TabFrom.PAGE, openerOpen = true))
        assertEquals(BackStep.START_PAGE, step(firstPage, TabFrom.PAGE, openerOpen = false))
    }

    @Test
    fun `a new tab opened over a page goes back to its start page, then to that page`() {
        assertEquals(BackStep.START_PAGE, step(firstPage, openerOpen = true))
        assertEquals(BackStep.OPENER, step(startPage, openerOpen = true))
    }

    @Test
    fun `a page opened from Home goes back to Home`() {
        assertEquals(BackStep.LEAVE, step(firstPage, TabFrom.OUTSIDE))
        assertEquals(BackStep.LEAVE, step(firstPage, TabFrom.OUTSIDE, openerOpen = true))
    }

    @Test
    fun `a file search result goes back to the results, and another tab goes its own way`() {
        assertEquals(BackStep.RESULTS, step(firstPage, TabFrom.OUTSIDE, openerOpen = true, results = FromResults.Page(7)))
        assertEquals(BackStep.START_PAGE, step(firstPage, results = FromResults.Page(8)))
    }

    @Test
    fun `a video's sheet closed goes back to the results, until the page under it moves on`() {
        val sheet = FromResults.Link(tabId = 7, address = "https://news.example/")
        assertEquals("not to the older page under the sheet", BackStep.RESULTS, step(laterPage, results = sheet))
        assertEquals(BackStep.PAGE, step(laterPage.copy(movedTo = "https://news.example/next"), results = sheet))
        assertEquals(BackStep.PAGE, step(laterPage, results = sheet.copy(tabId = 8)))
        assertEquals("over a tab's start page", BackStep.RESULTS, step(startPage, results = FromResults.Link(7, "")))
    }

    @Test
    fun `what was opened from the results is known again after Android closed the app, when pages are numbered anew`() {
        val sheet = FromResults.Link(tabId = 7, address = "https://news.example/")
        for (opened in listOf(sheet, FromResults.Page(7), FromResults.Link(7, ""))) {
            val saved = with(FromResultsSaver) { SaverScope { true }.save(opened) }!!
            assertEquals(opened, FromResultsSaver.restore(saved))
        }
        assertEquals(BackStep.RESULTS, step(laterPage.copy(navigationGeneration = 1), results = sheet))
    }
}
