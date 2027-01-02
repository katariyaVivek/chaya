package com.chaya.app.supercut

import com.chaya.app.subtitles.LineSearch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Navigation route for the full-screen clipped playlist reel. */
const val SUPERCUT_ROUTE = "supercut"

/**
 * Search results handed from the Library's *Said in videos* sheet to [SupercutScreen] without changing
 * `DownloadsScreen` or `Screen.kt`, modeled on [com.chaya.app.history.PagesToOpen].
 *
 * [pending] triggers navigation once inside `PendingIntentEffects` and is consumed immediately; [active] stays
 * populated while the reel is on the back stack (including when returning from the full player) until cleared.
 * [place] is the moment it was at, so coming back from a full video carries on there and not from the first.
 */
object SupercutToOpen {
    private val _pending = MutableStateFlow<LineSearch.Results?>(null)
    val pending: StateFlow<LineSearch.Results?> = _pending.asStateFlow()

    private val _active = MutableStateFlow<LineSearch.Results?>(null)
    val active: StateFlow<LineSearch.Results?> = _active.asStateFlow()

    /** The index of the moment the reel is at. Kept here because its player and screen end while a full video shows. */
    var place: Int = 0

    /** Queues [results] to open in the supercut reel if it contains at least one hit. */
    fun open(results: LineSearch.Results) {
        if (results.hits.isEmpty()) return
        place = 0
        _active.value = results
        _pending.value = results
    }

    /** Marks [results] as navigated to, unless newer results were queued meanwhile. */
    fun consume(results: LineSearch.Results) {
        _pending.compareAndSet(results, null)
    }

    /** Clears both pending navigation and active reel data (called when closing the reel or in tests). */
    fun clear() {
        _pending.value = null
        _active.value = null
        place = 0
    }
}
