package com.chaya.app.filesearch

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.chaya.app.ChayaApplication
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.platform.LinkState
import com.chaya.app.platform.PlatformChoice
import com.chaya.app.platform.PlatformLinks
import com.chaya.app.platform.WebViewSignIn
import com.chaya.app.platform.save
import com.chaya.app.subtitles.SubtitlePipeline
import com.chaya.app.torrent.TorrentLink
import kotlinx.coroutines.flow.StateFlow

/**
 * One *Find files* screen's search, kept while the screen is left for a video's sheet or a file's folder. Each screen on
 * the back stack has its own, so a search made from a folder leaves the results that folder came from as they were.
 * [handle] keeps what was asked while Android has the app closed.
 */
class FileSearchViewModel @JvmOverloads constructor(
    application: Application,
    private val handle: SavedStateHandle = SavedStateHandle(),
    links: PlatformLinks? = null,
) : AndroidViewModel(application) {
    private val app = application as ChayaApplication
    private val fileSearch = FileSearch(viewModelScope, app.platformEngine, app.searchMemory)
    private val links = links ?: PlatformLinks(viewModelScope, app.platformEngine, WebViewSignIn(application), readsPages = true)

    /** What is known of the result being saved, a video's page or an ordinary one; its sheet is open unless it is idle. */
    val linkState: StateFlow<LinkState> get() = links.state

    val run: StateFlow<FileSearchRun?> = fileSearch.run
    val downloads: StateFlow<List<DownloadTask>> get() = app.downloadManager.downloads

    init {
        handle.get<String>(WORDS)?.let { words ->
            val kind = SearchKind.entries.firstOrNull { it.name == handle.get<String>(KIND) }
            search(FileQuery(words, kind, newest = handle[NEWEST] ?: false, onlyMine = handle[ONLY_MINE] ?: false))
        }
    }

    /** The person's sites as they are now. */
    private fun mySites(): List<String> = MySites.from(app).addresses.value

    /** Searches for what is [asked], in the person's own sites too. */
    fun search(asked: FileQuery) {
        val sites = mySites()
        // Without sites there is nothing to search only
        val query = asked.copy(sites = sites, onlyMine = asked.onlyMine && sites.isNotEmpty())
        handle[WORDS] = query.words
        handle[KIND] = query.kind?.name
        handle[NEWEST] = query.newest
        handle[ONLY_MINE] = query.onlyMine
        fileSearch.search(query)
    }

    /** The screen was opened: for [words] from the address bar, or, blank, to go on from the last search. */
    fun open(words: String) {
        when {
            run.value != null -> Unit
            // Among every kind, whatever the last search was for
            words.isNotBlank() -> search(FileQuery(words))
            // Asked anew, so a site taken off the list since is left alone
            else -> fileSearch.lastAnywhere?.let(::search)
        }
    }

    fun tryAgain() = fileSearch.tryAgain(mySites())
    fun save(file: FoundFile) = app.downloadManager.startDownload(file.toDownload())

    /** Looks up what the page at [url] has to save; false when it is one that is only opened, such as a playlist. */
    fun lookUp(url: String): Boolean = links.look(url, allowOther = true)

    fun retryLink(useSignIn: Boolean = false) = links.retry(useSignIn)
    fun closeLink() = links.clear()

    /**
     * Saves what was looked up as [choice], and closes its sheet; whether it did. Addresses that may have expired are
     * looked up again first, and the sheet stays open to show the new ones.
     */
    fun saveLink(choice: PlatformChoice, subtitlePipeline: SubtitlePipeline?): Boolean {
        val found = links.freshFound() ?: return false
        app.downloadManager.save(found, choice, subtitlePipeline)
        links.clear()
        return true
    }

    /** As [saveLink], for the files at [indices] of a page that has several. */
    fun savePost(indices: List<Int>): Boolean {
        val post = links.freshAnswer() as? LinkState.FoundPost ?: return false
        app.downloadManager.save(post, indices.filter { it in post.items.indices })
        links.clear()
        return true
    }

    fun startTorrent(magnet: String, name: String?) = app.downloadManager.startTorrent(magnet, name)

    private companion object {
        // Not "words", which is the screen's own argument (Screen.FIND_WORDS)
        const val WORDS = "asked-words"
        const val KIND = "asked-kind"
        const val NEWEST = "asked-newest"
        const val ONLY_MINE = "asked-only-mine"
    }
}

/** The person's own sites, one list for every search screen. */
class MySitesViewModel(application: Application) : AndroidViewModel(application) {
    private val sites = SiteList(viewModelScope, MySites.from(application), (application as ChayaApplication).platformEngine)

    val mySites: StateFlow<List<String>> = sites.addresses
    val siteStates: StateFlow<Map<String, SiteState>> = sites.states

    fun addSite(address: String) = sites.add(address)
    fun removeSite(address: String) = sites.remove(address)
    fun readSites() = sites.read()
}

/** The addresses in [tasks], and which torrents, that are saved or on their way, so a file is not offered twice. */
internal fun savedAddresses(tasks: List<DownloadTask>): Set<String> =
    tasks.filter { it.state != DownloadState.FAILED && it.state != DownloadState.CANCELLED }
        .flatMapTo(HashSet()) { listOfNotNull(it.url, TorrentLink.idOf(it.url)) }
