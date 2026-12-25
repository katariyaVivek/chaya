package com.chaya.app.browser

/** How a tab came to be open, which says where Back goes once its page has no history left. Saved with the tab. */
enum class TabFrom {
    /** The bar's +, or the first tab: it began on the start page, so Back from its first page is that start page. */
    START,

    /** A page opened it (a link for a new window, *Open in new tab*, *Web search*): Back is that page. */
    PAGE,

    /** Picked outside the browser (a file search result, Paste a link on Home): Back is where it was picked. */
    OUTSIDE,
    ;

    companion object {
        /** [name] as saved; [START] for a tab saved before this was. */
        fun of(name: String): TabFrom = entries.firstOrNull { it.name == name } ?: START
    }
}

/**
 * What the browser was opened for from *Find files*, which waits under it: while that is what is shown, Back is the
 * results again.
 */
internal sealed interface FromResults {
    val tabId: Long

    /** A result's page, in the tab [tabId] opened for it: Back goes through the page's history first. */
    data class Page(override val tabId: Long) : FromResults

    /**
     * A video's sheet, over whatever page the tab [tabId] had, at [address] (empty for the start page): while it is
     * there, Back is the results at once. An address, unlike a page's number, is the same after Android closed the app.
     */
    data class Link(override val tabId: Long, val address: String) : FromResults
}

/** The address of the page on screen; empty on the start page. */
internal val BrowserUiState.shownAddress: String get() = if (homeVisible) "" else address

/** What Back does in the browser, for the phone's Back and the bar's arrow alike. */
internal enum class BackStep {
    /** Back in the page's own history. */
    PAGE,

    /** Closes the tab and shows the one it was opened from. */
    OPENER,

    /** The tab's start page, which it began on. */
    START_PAGE,

    /** The file search's results, which are under the browser; a tab opened for one of them closes. */
    RESULTS,

    /** Out of the browser: Home, or whatever is under it. */
    LEAVE;

    companion object {
        /**
         * [openerOpen]: the tab this one was opened from is still open. [results]: what was opened from *Find files*,
         * null when the browser was not opened from there. [tabId] and [page] are the tab shown and its page.
         */
        fun of(tabId: Long, page: BrowserUiState, from: TabFrom, openerOpen: Boolean, results: FromResults?): BackStep = when {
            results is FromResults.Link && results.tabId == tabId && results.address == page.shownAddress -> RESULTS
            page.canGoBack -> PAGE
            results is FromResults.Page && results.tabId == tabId -> RESULTS
            openerOpen && (page.homeVisible || from == TabFrom.PAGE) -> OPENER
            page.homeVisible || from == TabFrom.OUTSIDE -> LEAVE
            else -> START_PAGE
        }
    }
}
