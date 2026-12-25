package com.chaya.app.torrent

import android.os.Build
import kotlinx.coroutines.Job
import java.io.File
import java.io.IOException

/** Fetches a torrent's files from the people who share it. Sharing back ends with the download, however it ends. */
interface TorrentDownloader {
    /** What becomes of one download, told off the main thread. After [stop] or an ending nothing more is told. */
    interface Listener {
        /**
         * Its files are known: [totalBytes] in all, called [name], of which [hereBytes] are here from an earlier run.
         * An exception thrown here ends the download as [failed].
         */
        fun found(name: String, totalBytes: Long, hereBytes: Long)

        /** [downloadedBytes] are here, from [people] at the moment; [totalBytes] is null until the files are known. */
        fun progress(downloadedBytes: Long, totalBytes: Long?, people: Int)

        /** Every file is whole, in the `files` folder ([filesIn]), and no longer shared. */
        fun finished()

        fun failed(error: Throwable)
    }

    /**
     * Fetches the torrent of [magnet] into [folder], going on from what is already there. A download of the same [id]
     * that still runs is stopped first.
     */
    fun start(id: Long, magnet: String, folder: File, listener: Listener)

    /** Stops download [id], keeping what it has. The job ends once nothing of it is written or shared any more. */
    fun stop(id: Long): Job

    companion object {
        /** The torrent library Chaya carries needs Android 9; before it, torrents are handed to another app. */
        fun runsOn(sdk: Int = Build.VERSION.SDK_INT): Boolean = sdk >= Build.VERSION_CODES.P

        /** Where in a download's [folder] its files are. */
        fun filesIn(folder: File): File = File(folder, "files")

        /** What is known of a torrent in [folder] and which parts of it are here, to go on from. */
        fun resumeFileIn(folder: File): File = File(folder, "resume")
    }
}

/** The torrent library could not go on, for a reason that is not the phone's storage or connection. */
class TorrentException(message: String, cause: Throwable? = null) : IOException(message, cause)
