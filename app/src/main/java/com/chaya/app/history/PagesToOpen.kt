package com.chaya.app.history

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What the browser is asked to open: an address or words to search for, in the tab shown or a tab of its own. [paste]
 * is the bar's Paste a link on Home or in the Library: the browser opens what was copied, read once it is on screen.
 */
data class PageToOpen(val text: String, val newTab: Boolean = false, val paste: Boolean = false)

/**
 * A page picked on the History or Bookmarks screen, words a page's *Web search* asked for, or a paste, held until the browser
 * is on screen to open it, as [com.chaya.app.SharedLinks] does for a link shared from another app.
 */
object PagesToOpen {
    private val _pending = MutableStateFlow<PageToOpen?>(null)
    val pending: StateFlow<PageToOpen?> = _pending.asStateFlow()

    /** Opens [url] in the tab shown. */
    fun open(url: String) = offer(PageToOpen(url))

    /** Opens [text], an address or words to search for, in a new tab. */
    fun openInNewTab(text: String) = offer(PageToOpen(text, newTab = true))

    /**
     * What the person copied, from the bar's Paste a link on Home or in the Library. The browser reads the clipboard once
     * it is on screen: Android lets only the app in front read it, and only when the person asked.
     */
    fun paste() {
        _pending.value = PageToOpen("", newTab = true, paste = true)
    }

    private fun offer(page: PageToOpen) {
        if (page.text.isNotBlank()) _pending.value = page
    }

    /** Marks [page] as opened, unless another was asked for meanwhile. */
    fun consume(page: PageToOpen) {
        _pending.compareAndSet(page, null)
    }
}
