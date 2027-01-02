package com.chaya.app.torrent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.Address
import org.libtorrent4j.AlertListener
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentStatus
import org.libtorrent4j.Vectors
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.SaveResumeDataAlert
import org.libtorrent4j.alerts.TorrentAlert
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.ip_filter
import org.libtorrent4j.swig.libtorrent
import org.libtorrent4j.swig.settings_pack
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * [TorrentDownloader] with libtorrent. Its session, the part that others on the internet can reach, is there only while
 * a torrent downloads: it starts with the first and ends with the last, so Chaya shares nothing and answers nobody
 * between downloads. Nor is the library itself loaded before then: nothing of it may be touched as this is made, which
 * is as the app starts. All calls to the session are made from one thread at a time ([scope]).
 *
 * [openInternet] is false in tests: the session then stays on the phone itself (127.0.0.1).
 */
class LibtorrentDownloader(
    private val openInternet: Boolean = true,
    private val lookEveryMillis: Long = 500,
    private val prepareNative: (suspend () -> File)? = null,
) : TorrentDownloader {
    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val jobs = HashMap<Long, Job>()

    /** One for each torrent: the session has it once, so one removed and added again waits for the first to be gone. */
    private val turns = ConcurrentHashMap<String, Mutex>()

    private var session: SessionManager? = null
    private var using = 0

    /** Waits for a torrent's resume data, by its infohash; null when the library could not give it. */
    private val awaited = HashMap<String, CompletableDeferred<ByteArray?>>()

    /** Earlier in-flight resume-data requests per infohash whose caller cancelled or timed out before their alert arrived. */
    private val abandoned = HashMap<String, Int>()

    /** Whether anyone can reach Chaya as a sharer now. */
    internal val isOnline: Boolean get() = session != null

    /** Test hook invoked during shutdown before [SessionManager.remove] removes the handle. */
    internal var beforeShutdownRemove: (suspend () -> Unit)? = null

    @OptIn(DelicateCoroutinesApi::class)
    override fun start(id: Long, magnet: String, folder: File, listener: TorrentDownloader.Listener) {
        synchronized(jobs) {
            val before = jobs[id]?.also { it.cancel() }
            val job = scope.launch(start = CoroutineStart.ATOMIC) {
                if (before != null) {
                    withContext(NonCancellable) { before.cancelAndJoin() }
                }
                currentCoroutineContext().ensureActive()
                fetch(magnet, folder, listener)
            }
            jobs[id] = job
            job.invokeOnCompletion {
                synchronized(jobs) {
                    if (jobs[id] === job) jobs.remove(id)
                }
            }
        }
    }

    override fun stop(id: Long): Job = synchronized(jobs) {
        jobs[id]?.also { it.cancel() } ?: Job().apply { complete() }
    }

    private suspend fun fetch(magnet: String, folder: File, listener: TorrentDownloader.Listener) {
        try {
            prepareNative?.invoke()?.let { file ->
                file.setReadOnly()
                System.setProperty("libtorrent4j.jni.path", file.absolutePath)
            }
            val session = open()
            try {
                turns.getOrPut(TorrentLink.idOf(magnet).orEmpty(), ::Mutex).withLock { download(session, magnet, folder, listener) }
            } finally {
                close()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LinkageError) {
            // A phone the library was not made for
            return listener.failed(TorrentException("Torrents can't be downloaded on this phone", e))
        } catch (e: Exception) {
            // Something that went wrong once it was stopped is nobody's business any more
            currentCoroutineContext().ensureActive()
            return listener.failed(e)
        }
        // Nor is it told as finished when it was stopped while it wound down
        currentCoroutineContext().ensureActive()
        // Told only now that nobody is served any more
        listener.finished()
    }

    private suspend fun download(session: SessionManager, magnet: String, folder: File, listener: TorrentDownloader.Listener) {
        val handle = add(session, magnet, folder)
        val key = handle.infoHash().toHex()
        try {
            var known = false
            var keptAt = System.nanoTime()
            while (true) {
                val status = handle.status(true)
                if (status.errorCode().isError) throw failureOf(status)
                // Not before the files here are checked: until then it has counted only some of what is here
                if (status.hasMetadata() && !known && !isChecking(status)) {
                    listener.found(status.name(), status.totalWanted(), status.totalWantedDone())
                    keep(handle, folder)
                    known = true
                }
                if (known && status.isFinished) break
                // While what is here is being checked, it counts up again from nothing
                if (!isChecking(status)) {
                    listener.progress(status.totalWantedDone(), status.totalWanted().takeIf { known }, status.numPeers())
                }
                if (known && System.nanoTime() - keptAt > KEEP_EVERY_NANOS) {
                    keep(handle, folder)
                    keptAt = System.nanoTime()
                }
                delay(lookEveryMillis)
            }
        } finally {
            withContext(NonCancellable) {
                handle.unsetFlags(TorrentFlags.AUTO_MANAGED)
                handle.pause()
                try {
                    // Also has what is still in memory written to the files; best-effort so a write error
                    // never hides the cancellation or failure that ended the download.
                    try {
                        keep(handle, folder)
                    } catch (_: IOException) {
                        // Resume data is optional: the next run checks the files that are already on disk.
                    }
                    beforeShutdownRemove?.invoke()
                } finally {
                    session.remove(handle)
                    synchronized(awaited) {
                        awaited.remove(key)
                        abandoned.remove(key)
                    }
                }
            }
        }
    }

    private fun add(session: SessionManager, magnet: String, folder: File): TorrentHandle {
        val params = prepare(magnet, folder)
        val error = error_code()
        val handle = TorrentHandle(session.swig().add_torrent(params.swig(), error))
        if (error.value() != 0) throw TorrentException("The torrent couldn't be started: ${error.message()}")
        // A resumed info dict can still carry web seeds of its own; drop them too
        handle.urlSeeds().forEach(handle::removeUrlSeed)
        return handle
    }

    /** Builds sanitized torrent parameters from [magnet] and any saved resume file in [folder]. */
    internal fun prepare(magnet: String, folder: File): AddTorrentParams {
        val files = TorrentDownloader.filesIn(folder).apply { mkdirs() }
        val linked = try {
            AddTorrentParams.parseMagnetUri(magnet)
        } catch (e: IllegalArgumentException) {
            throw TorrentException("This torrent link can't be read", e)
        }
        // Torrents come from peers, never third-party HTTP web seeds embedded via ws=
        linked.urlSeeds = emptyList()
        // Those the link names are asked again: what was kept leaves out who was not connected at that moment
        val params = resumed(TorrentDownloader.resumeFileIn(folder))?.also { saved ->
            saved.urlSeeds = emptyList()
            saved.peers(saved.peers() + linked.peers())
        } ?: linked
        if (openInternet) {
            val filter = localIpFilter()
            val blocked = ip_filter.access_flags.blocked.swigValue().toLong()
            params.peers(params.peers().filter { (filter.access(it.address().swig()) and blocked) == 0L })
        }
        params.savePath = files.absolutePath
        // Not queued behind others, and going
        params.flags = params.flags.and_(TorrentFlags.PAUSED.inv()).and_(TorrentFlags.AUTO_MANAGED.inv())
            .or_(TorrentFlags.DUPLICATE_IS_ERROR)
        return params
    }

    /** What an earlier run kept; null to start from the link, which finds and checks the files that are here. */
    private fun resumed(kept: File): AddTorrentParams? {
        if (!kept.isFile) return null
        val error = error_code()
        val params = libtorrent.read_resume_data_ex(Vectors.bytes2byte_vector(kept.readBytes()), error)
        return if (error.value() == 0) AddTorrentParams(params) else null
    }

    /** Writes down which parts are here, with the torrent's own description, so going on needs neither again. */
    private suspend fun keep(handle: TorrentHandle, folder: File) {
        if (!handle.isValid) return
        val key = handle.infoHash().toHex()
        val bytes = requestResumeData(key) {
            handle.saveResumeData(TorrentHandle.SAVE_INFO_DICT.or_(TorrentHandle.FLUSH_DISK_CACHE))
        } ?: return
        val file = TorrentDownloader.resumeFileIn(folder)
        val writing = File(folder, "resume.new")
        try {
            writing.writeBytes(bytes)
            if (!writing.renameTo(file)) throw IOException("The torrent's progress couldn't be kept")
        } catch (e: IOException) {
            if (writing.isFile) writing.delete()
            throw e
        }
    }

    internal suspend fun requestResumeData(
        key: String,
        waitMillis: Long = ANSWER_WAIT_MILLIS,
        request: () -> Unit,
    ): ByteArray? {
        val answer = CompletableDeferred<ByteArray?>()
        synchronized(awaited) {
            awaited[key] = answer
        }
        try {
            request()
        } catch (t: Throwable) {
            synchronized(awaited) {
                if (awaited[key] === answer) awaited.remove(key)
            }
            throw t
        }
        return try {
            withTimeoutOrNull(waitMillis) { answer.await() }
        } finally {
            synchronized(awaited) {
                if (awaited[key] === answer) {
                    awaited.remove(key)
                    abandoned[key] = (abandoned[key] ?: 0) + 1
                }
            }
        }
    }

    internal fun onResumeDataAlert(key: String, bytes: ByteArray?) {
        val target = synchronized(awaited) {
            val skip = abandoned[key] ?: 0
            if (skip > 0) {
                if (skip == 1) abandoned.remove(key) else abandoned[key] = skip - 1
                null
            } else {
                awaited.remove(key)
            }
        } ?: return
        target.complete(bytes)
    }

    internal fun hasAwaited(key: String): Boolean = synchronized(awaited) { awaited.containsKey(key) }

    private val answers = object : AlertListener {
        override fun types(): IntArray = intArrayOf(AlertType.SAVE_RESUME_DATA.swig(), AlertType.SAVE_RESUME_DATA_FAILED.swig())

        override fun alert(alert: Alert<*>) {
            val key = (alert as? TorrentAlert<*>)?.handle()?.infoHash()?.toHex() ?: return
            // Read here: the library frees what an alert holds once this returns
            val bytes = (alert as? SaveResumeDataAlert)?.let { AddTorrentParams.writeResumeDataBuf(it.params()) }
            onResumeDataAlert(key, bytes)
        }
    }

    private fun open(): SessionManager {
        using++
        session?.let { return it }
        return try {
            val params = SessionParams(settings()).apply {
                // Keep the phone from contacting loopback, LAN, or link-local peers in production
                if (openInternet) swig().setIp_filter(localIpFilter())
            }
            SessionManager().also {
                it.addListener(answers)
                it.start(params)
                // libtorrent 2.x exempts local peers from upload_rate_limit via the default peer_class_filter;
                // assign every address to global_peer_class_id so the 100 KB/s upload cap applies to all peers
                it.swig().set_peer_class_filter(globalPeerClassFilter())
                session = it
            }
        } catch (e: Throwable) {
            using--
            throw e
        }
    }

    /** Current session, only while a torrent is running (exposed for tests to inspect filters and settings). */
    internal val activeSession: SessionManager? get() = session

    private fun close() {
        if (--using > 0) return
        session?.stop()
        session = null
        synchronized(awaited) {
            awaited.clear()
            abandoned.clear()
        }
    }

    private fun settings() = SettingsPack().apply {
        fun set(name: settings_pack.bool_types, on: Boolean) = setBoolean(name.swigValue(), on)
        fun set(name: settings_pack.int_types, value: Int) = setInteger(name.swigValue(), value)
        // Any free port; the router is not asked to open one, and the home network is not told
        listenInterfaces(if (openInternet) "0.0.0.0:0,[::]:0" else "127.0.0.1:0")
        set(settings_pack.bool_types.enable_upnp, false)
        set(settings_pack.bool_types.enable_natpmp, false)
        set(settings_pack.bool_types.enable_lsd, false)
        set(settings_pack.bool_types.enable_dht, openInternet)
        set(settings_pack.bool_types.apply_ip_filter_to_trackers, true)
        // Neither the app nor its version is told to anyone
        anonymousMode(true)
        // A Google server otherwise asked for the phone's address, for sharing with web pages
        webtorrentStunServer = ""
        // Never contact HTTP web seeds even if torrent metadata lists one
        set(settings_pack.int_types.max_web_seed_connections, 0)
        // Enough to be given pieces in return, not enough to use up a data plan
        set(settings_pack.int_types.upload_rate_limit, UPLOAD_BYTES_A_SECOND)
        set(settings_pack.int_types.connections_limit, MOST_CONNECTIONS)
        stopTrackerTimeout(1)
    }

    private fun isChecking(status: TorrentStatus) =
        status.state() == TorrentStatus.State.CHECKING_FILES || status.state() == TorrentStatus.State.CHECKING_RESUME_DATA

    private fun failureOf(status: TorrentStatus): IOException {
        val error = status.errorCode()
        // Said as the rest of the app says it, so a full phone is told as one
        return if (error.value == NO_SPACE) IOException("No space left on device") else TorrentException(error.message)
    }

    private companion object {
        const val KEEP_EVERY_NANOS = 30_000_000_000L
        const val ANSWER_WAIT_MILLIS = 10_000L
        const val UPLOAD_BYTES_A_SECOND = 100 * 1024
        const val MOST_CONNECTIONS = 100

        /** `ENOSPC`. */
        const val NO_SPACE = 28

        /** libtorrent's `session::global_peer_class_id` bitmask (`1 << 0`), subject to `upload_rate_limit`. */
        const val GLOBAL_PEER_CLASS_MASK = 1L

        val NON_PUBLIC_IPV4_RANGES = listOf(
            "0.0.0.0" to "0.255.255.255", // 0.0.0.0/8 unspecified
            "10.0.0.0" to "10.255.255.255", // 10.0.0.0/8 RFC 1918
            "100.64.0.0" to "100.127.255.255", // 100.64.0.0/10 CGNAT
            "127.0.0.0" to "127.255.255.255", // 127.0.0.0/8 loopback
            "169.254.0.0" to "169.254.255.255", // 169.254.0.0/16 link-local
            "172.16.0.0" to "172.31.255.255", // 172.16.0.0/12 RFC 1918
            "192.168.0.0" to "192.168.255.255", // 192.168.0.0/16 RFC 1918
        )

        val NON_PUBLIC_IPV6_RANGES = listOf(
            "::" to "::", // ::/128 unspecified
            "::1" to "::1", // ::1/128 loopback
            "fc00::" to "fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff", // fc00::/7 unique-local
            "fe80::" to "febf:ffff:ffff:ffff:ffff:ffff:ffff:ffff", // fe80::/10 link-local
        ) + NON_PUBLIC_IPV4_RANGES.map { (first, last) -> "::ffff:$first" to "::ffff:$last" }

        fun localIpFilter(): ip_filter = ip_filter().apply {
            val blocked = ip_filter.access_flags.blocked.swigValue().toLong()
            for ((first, last) in NON_PUBLIC_IPV4_RANGES + NON_PUBLIC_IPV6_RANGES) {
                add_rule(Address.parseIp(first).swig(), Address.parseIp(last).swig(), blocked)
            }
        }

        fun globalPeerClassFilter(): ip_filter = ip_filter().apply {
            add_rule(Address.parseIp("0.0.0.0").swig(), Address.parseIp("255.255.255.255").swig(), GLOBAL_PEER_CLASS_MASK)
            add_rule(
                Address.parseIp("::").swig(),
                Address.parseIp("ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff").swig(),
                GLOBAL_PEER_CLASS_MASK,
            )
        }
    }
}
