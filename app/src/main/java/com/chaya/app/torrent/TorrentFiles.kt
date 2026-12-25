package com.chaya.app.torrent

import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.library.FileKind
import com.chaya.app.library.kindOf
import java.io.File
import java.nio.file.Files

/** What the files of a torrent that is whole become in the Library. */
internal object TorrentFiles {
    /** With more files than this (a program's folder, say) the Library gets one ZIP of them, not a tile for each. */
    private const val MOST_TILES = 100

    /** The files in [folder], the one it is most likely about first: pictures in their order, else the largest. */
    fun wholeIn(folder: File): List<File> {
        val files = folder.walk()
            // A link could name any file of the app's
            .onEnter { !Files.isSymbolicLink(it.toPath()) }
            // The library's own store of pieces that belong to files not asked for
            .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) && !(it.name.startsWith(".") && it.extension == "parts") }
            .sortedBy { it.path.lowercase() }
            .toList()
        val largest = files.maxByOrNull { it.length() }
        return if (largest == null || arePictures(files)) files else listOf(largest) + (files - largest)
    }

    fun needZip(files: List<File>): Boolean = files.size > MOST_TILES && !arePictures(files)

    /**
     * [files], in the order of [ids], as finished downloads: the torrent's own [task] becomes the first. Pictures alone
     * are one post, as an album is; anything else is a tile of its own.
     */
    fun asTasks(task: DownloadTask, files: List<File>, ids: List<Long>, mimeTypeOf: (String) -> String?, now: Long): List<DownloadTask> {
        val name = task.title ?: task.fileName
        val album = files.size > 1 && arePictures(files)
        return files.mapIndexed { index, file ->
            task.copy(
                id = ids[index],
                fileName = file.name,
                mimeType = mimeTypeOf(file.name),
                filePath = file.absolutePath,
                title = if (album) "$name (${index + 1} of ${files.size})" else file.nameWithoutExtension.ifBlank { file.name },
                thumbnailUrl = task.thumbnailUrl.takeIf { index == 0 },
                groupKey = if (album) "${task.url}\n${task.id}" else null,
                downloadedBytes = file.length(),
                totalBytes = file.length(),
                state = DownloadState.COMPLETED,
                error = null,
                step = null,
                bytesPerSecond = 0L,
                updatedAt = now,
            )
        }
    }

    private fun arePictures(files: List<File>) = files.all { kindOf(null, it.name) == FileKind.PICTURE }
}
