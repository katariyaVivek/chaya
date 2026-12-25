package com.chaya.app.torrent

import kotlinx.coroutines.Job
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Downloads no torrent: remembers what it was asked, and the test says what becomes of it. */
class FakeTorrents : TorrentDownloader {
    class Run(val id: Long, val magnet: String, val folder: File, val listener: TorrentDownloader.Listener) {
        fun write(path: String, size: Int = 10) =
            File(TorrentDownloader.filesIn(folder), path).apply { parentFile!!.mkdirs(); writeBytes(ByteArray(size)) }
    }

    val runs = CopyOnWriteArrayList<Run>()
    val stopped = CopyOnWriteArrayList<Long>()

    override fun start(id: Long, magnet: String, folder: File, listener: TorrentDownloader.Listener) {
        runs += Run(id, magnet, folder, listener)
    }

    override fun stop(id: Long): Job {
        stopped += id
        return Job().apply { complete() }
    }
}
