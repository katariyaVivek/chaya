package com.chaya.app.filesearch

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.chaya.app.ChayaApplication
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import kotlinx.coroutines.flow.StateFlow

/** The file search, kept while its screen is left for a video's sheet or a file's folder. */
class FileSearchViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as ChayaApplication
    private val fileSearch = FileSearch(viewModelScope, app.platformEngine)

    val run: StateFlow<FileSearchRun?> = fileSearch.run
    val downloads: StateFlow<List<DownloadTask>> get() = app.downloadManager.downloads

    fun search(words: String, kind: SearchKind?) = fileSearch.search(words, kind)
    fun tryAgain() = fileSearch.tryAgain()
    fun save(file: FoundFile) = app.downloadManager.startDownload(file.toDownload())
}

/** The addresses in [tasks] that are saved or on their way, so a file is not offered twice. */
internal fun savedAddresses(tasks: List<DownloadTask>): Set<String> =
    tasks.filter { it.state != DownloadState.FAILED && it.state != DownloadState.CANCELLED }.mapTo(HashSet()) { it.url }
