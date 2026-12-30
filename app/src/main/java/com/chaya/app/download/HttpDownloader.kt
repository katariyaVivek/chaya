package com.chaya.app.download

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URLDecoder
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Downloads a single file over HTTP with progress reporting, resume support
 * (`Range` header) and cancellation.
 *
 * Cancellation is *silent*: [cancel] stops the transfer without invoking any
 * callback, so [DownloadManager] stays the single owner of state transitions.
 *
 * A file fetched in pieces ([chunkBytesFor]) can have [piecesAtOnce] of them on the way at the same time, each
 * written at its own place in the file; [PieceLog] keeps which are whole so a resume fetches only the rest.
 */
class HttpDownloader(
    client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor(SafeRedirectInterceptor())
        .build(),
    /** How many bytes to ask for per request, or null for the whole file in one request. */
    private val chunkBytesFor: (url: String) -> Long? = ::youTubeChunkBytes,
    /** How many pieces of a file fetched in pieces are asked for at once; 1 fetches them one after another. */
    private val piecesAtOnce: Int = 1,
    /** Upper bound on waiting for a retiring transfer's writers to close their files and exit. */
    private val awaitIdleTimeoutMs: Long = DEFAULT_AWAIT_IDLE_TIMEOUT_MS,
) : MediaDownloader {

    private val client: OkHttpClient = client.withSafeRedirects()

    /** Everything one download has open, so cancel reaches every piece on the way and callers can await writer exit. */
    private class Transfer(
        val taskId: Long,
        val path: String,
        private val onIdle: (Transfer) -> Unit,
    ) {
        private val calls = mutableSetOf<okhttp3.Call>()
        private val activeWorkers = AtomicInteger(1)
        private val idle = CountDownLatch(1)

        @Volatile
        var cancelled = false
            private set

        /** Registers [call]; false (and the call cancelled) when the download was cancelled already. */
        fun add(call: okhttp3.Call): Boolean = synchronized(this) {
            if (cancelled) {
                call.cancel()
                false
            } else {
                calls += call
                true
            }
        }

        fun remove(call: okhttp3.Call) = synchronized(this) { calls -= call }

        /** Stops every call without marking the download cancelled: one piece failed, so the others stop too. */
        fun stopCalls() = synchronized(this) { calls.toList() }.forEach { it.cancel() }

        /**
         * Marks the download cancelled before waiting for the lock, so a restart holding it sends nothing more;
         * non-blocking so UI callers can stop a transfer without waiting on I/O threads.
         */
        fun cancel() {
            // Before the lock: a restart holds it while it deletes the partial file, and must find this when it goes on
            cancelled = true
            stopCalls()
        }

        fun enterWorker() {
            activeWorkers.incrementAndGet()
        }

        fun leaveWorker() {
            if (activeWorkers.decrementAndGet() == 0) {
                idle.countDown()
                onIdle(this)
            }
        }

        /** Cancels active calls and waits up to [timeoutMs] for every worker to close its files and exit. */
        fun awaitIdle(timeoutMs: Long): Boolean {
            cancel()
            if (idle.count == 0L) return true
            if (timeoutMs <= 0L) return false
            return try {
                idle.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                idle.count == 0L
            }
        }
    }

    private val transfers = mutableMapOf<Long, Transfer>()
    private val liveByTask = mutableMapOf<Long, MutableSet<Transfer>>()
    private val liveByPath = mutableMapOf<String, MutableSet<Transfer>>()

    private fun canonicalPath(file: File): String = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }

    private fun onTransferIdle(transfer: Transfer) {
        synchronized(transfers) {
            if (transfers[transfer.taskId] === transfer) {
                transfers.remove(transfer.taskId)
            }
            liveByTask[transfer.taskId]?.let { set ->
                set.remove(transfer)
                if (set.isEmpty()) liveByTask.remove(transfer.taskId)
            }
            liveByPath[transfer.path]?.let { set ->
                set.remove(transfer)
                if (set.isEmpty()) liveByPath.remove(transfer.path)
            }
        }
    }

    /**
     * Start downloading [url] into [saveFile].
     *
     * @param fromBytes resume offset; a partial file must already exist.
     * @param onMeta invoked once per response with the server-suggested
     *   filename from `Content-Disposition` (null if absent), BEFORE any byte
     *   is written — safe to rename [saveFile] inside this callback.
     * @param onProgress throttled progress callback.
     * @param onComplete terminal result. Never called after [cancel].
     */
    override fun start(
        taskId: Long,
        url: String,
        saveFile: File,
        userAgent: String?,
        cookies: String?,
        referer: String?,
        fromBytes: Long,
        onMeta: ((suggestedName: String?) -> Unit)?,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
        onComplete: (Result<File>) -> Unit
    ) {
        val requestBuilder = Request.Builder()
            .url(url)
            .header("Accept-Encoding", "identity")

        userAgent?.let { requestBuilder.header("User-Agent", it) }
        cookies?.let { requestBuilder.header("Cookie", it) }
        if (!referer.isNullOrBlank()) {
            requestBuilder.header("Referer", referer)
        }
        // The headers every piece is asked with; each gets its own Range.
        val base = requestBuilder.build()

        val path = canonicalPath(saveFile)
        val transfer = Transfer(taskId, path, ::onTransferIdle)
        val prior = synchronized(transfers) {
            val existing = (liveByTask[taskId].orEmpty() + liveByPath[path].orEmpty()).distinct()
            transfers[taskId] = transfer
            liveByTask.getOrPut(taskId) { mutableSetOf() }.add(transfer)
            liveByPath.getOrPut(path) { mutableSetOf() }.add(transfer)
            existing
        }

        val chunkBytes: Long?
        val from: Long
        val pieces: PieceLog?
        val firstPiece: Int?
        val call: okhttp3.Call
        try {
            if (prior.isNotEmpty()) {
                prior.forEach { it.cancel() }
                val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(awaitIdleTimeoutMs)
                for (old in prior) {
                    if (transfer.cancelled) {
                        transfer.leaveWorker()
                        return
                    }
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
                    if (remainingMs <= 0L) break
                    old.awaitIdle(remainingMs)
                    if (Thread.currentThread().isInterrupted) break
                }
            }
            if (transfer.cancelled) {
                transfer.leaveWorker()
                return
            }
            saveFile.parentFile?.mkdirs()
            chunkBytes = chunkBytesFor(url)
            // A record of pieces that cannot be used (unreadable, another piece size, or not fetched in pieces any more)
            // leaves a file whose length proves nothing, since pieces are written at their place beyond a gap: start over.
            from = if (PieceLog.fileFor(saveFile).exists() && !recordUsable(saveFile, chunkBytes)) {
                saveFile.delete()
                PieceLog.deleteRecordAndTemps(saveFile)
                0L
            } else {
                fromBytes
            }
            // Several pieces at once need a record of which are whole; one after another, the file's length says it.
            pieces = chunkBytes?.takeIf { piecesAtOnce > 1 }?.let { PieceLog.load(saveFile, it, from) }
            // The first piece missing: where a download several at a time starts.
            firstPiece = pieces?.firstMissing()
            call = client.newCall(buildRequest(base, chunkBytes, pieces, firstPiece, from))
            if (!transfer.add(call)) {
                transfer.leaveWorker()
                return
            }
        } catch (t: Throwable) {
            transfer.leaveWorker()
            throw t
        }

        call.enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: IOException) {
                val report = try {
                    !call.isCanceled() && !transfer.cancelled
                } finally {
                    transfer.leaveWorker()
                }
                // Silent when cancelled — manager owns the state machine.
                if (report && !transfer.cancelled) onComplete(Result.failure(e))
            }

            // The call stays registered until its body is fully read: it used to be dropped as soon as
            // the headers arrived, so a pause, cancel or delete during the transfer found nothing to
            // cancel and the body kept streaming into the file, then reported success.
            override fun onResponse(call: okhttp3.Call, response: Response) {
                val completion = try {
                    transfer(call, response, from, pieces, firstPiece)
                } catch (e: IOException) {
                    // Lost while the start of the answer was looked at. OkHttp only logs what is thrown here.
                    if (!call.isCanceled() && !transfer.cancelled) Result.failure(e) else null
                } finally {
                    transfer.leaveWorker()
                }
                if (completion != null && !transfer.cancelled) {
                    onComplete(completion)
                }
            }

            private fun transfer(
                call: okhttp3.Call,
                response: Response,
                from: Long,
                pieces: PieceLog?,
                firstPiece: Int?,
                restarted: Boolean = false,
            ): Result<File>? {
                // The call fetching right now: a download fetched in pieces moves on to a new call for each one.
                var current = call
                var restart = false
                response.use { resp ->
                    if (current.isCanceled() || transfer.cancelled) return null

                    if (resp.code == 416 && from > 0 && isWhole(resp, saveFile, from)) {
                        // Asked for bytes past the end of a file that is all here: nothing is left to fetch.
                        onProgress(from, from)
                        if (current.isCanceled() || transfer.cancelled) return null
                        return Result.success(saveFile)
                    }

                    if (resp.code == 416 && !restarted && (from > 0 || PieceLog.fileFor(saveFile).exists())) {
                        // Range no longer fits the remote file (or its piece log is stale): clear it and start once from byte 0.
                        restart = true
                        return@use
                    }

                    if (!resp.isSuccessful) {
                        return if (!current.isCanceled() && !transfer.cancelled) {
                            Result.failure(IOException("HTTP ${resp.code}: ${resp.message}"))
                        } else {
                            null
                        }
                    }

                    // Anything but a 206 is written from the start, over what is here
                    if ((from == 0L || resp.code != 206) && isWebPage(resp, saveFile)) {
                        return if (!current.isCanceled() && !transfer.cancelled) {
                            Result.failure(WebPageInsteadException())
                        } else {
                            null
                        }
                    }

                    if (pieces != null && firstPiece != null) {
                        if (resp.code == 206) {
                            onMeta?.invoke(parseContentDisposition(resp.header("Content-Disposition")))
                            if (current.isCanceled() || transfer.cancelled) return null
                            return fetchInPieces(transfer, base, resp, firstPiece, pieces, saveFile, onProgress)
                        }
                        // The server sends the whole file whatever was asked: written from the start, below.
                        pieces.delete()
                    }

                    if (resp.code == 206 && contentRangeStart(resp.header("Content-Range")) != from) {
                        // Not the bytes asked for: they cannot be appended to what is here.
                        if (from == 0L) {
                            return if (!current.isCanceled() && !transfer.cancelled) {
                                Result.failure(IOException("The server answered a different range than asked for"))
                            } else {
                                null
                            }
                        }
                        restart = true
                        return@use
                    }

                    // Server ignored our Range header and returned the whole body —
                    // restart from zero instead of corrupting the partial file.
                    val resumed = resp.code == 206 && from > 0
                    // Fetching in pieces only makes sense once the server has shown it honours ranges.
                    val pieceBytes = chunkBytes.takeIf { resp.code == 206 }

                    val body = resp.body ?: run {
                        return if (!current.isCanceled() && !transfer.cancelled) {
                            Result.failure(IOException("Empty response body"))
                        } else {
                            null
                        }
                    }

                    val totalBytes: Long? = when {
                        resp.code == 206 -> {
                            val range = resp.header("Content-Range") ?: ""
                            val idx = range.lastIndexOf('/')
                            if (idx >= 0) range.substring(idx + 1).toLongOrNull()?.takeIf { it > 0 }
                            else null
                        }
                        else -> body.contentLength().takeIf { it > 0 }
                    }

                    // Report server-suggested name before first write so callers can rename.
                    onMeta?.invoke(parseContentDisposition(resp.header("Content-Disposition")))
                    if (current.isCanceled() || transfer.cancelled) return null

                    val append = resumed
                    var downloaded = if (resumed) from else 0L
                    var pieceStart = downloaded

                    val buffer = ByteArray(64 * 1024)
                    var lastReportBytes = downloaded
                    var lastReportTime = System.currentTimeMillis()
                    var piece = resp
                    var source = body.source()

                    try {
                        FileOutputStream(saveFile, append).use { stream ->
                            while (true) {
                                if (current.isCanceled() || transfer.cancelled) return null  // silent cancel
                                val read = source.read(buffer)
                                if (current.isCanceled() || transfer.cancelled) return null  // silent cancel
                                if (read == -1) {
                                    val total = totalBytes
                                    if (resp.code != 206 || total == null || downloaded >= total) break
                                    if (downloaded <= pieceStart) {
                                        throw IOException("The server sent no bytes for bytes $downloaded-")
                                    }
                                    // This piece is done; ask for the next one on a call cancel can reach.
                                    if (piece !== resp) {
                                        piece.close()
                                        piece = resp
                                    }
                                    val nextRange = if (pieceBytes != null) {
                                        rangeFrom(downloaded, pieceBytes, total)
                                    } else {
                                        "bytes=$downloaded-"
                                    }
                                    val next = client.newCall(
                                        base.newBuilder().header("Range", nextRange).build()
                                    )
                                    transfer.remove(current)
                                    if (!transfer.add(next)) return null  // cancelled between pieces
                                    current = next
                                    pieceStart = downloaded
                                    piece = next.execute()
                                    if (current.isCanceled() || transfer.cancelled) return null
                                    if (piece.code != 206) {
                                        throw IOException("HTTP ${piece.code}: ${piece.message} for bytes $downloaded-")
                                    }
                                    val rangeHeader = piece.header("Content-Range")
                                    if (contentRangeStart(rangeHeader) != downloaded) {
                                        throw IOException("The server answered a different range than asked for")
                                    }
                                    val pieceTotal = contentRangeTotal(rangeHeader)
                                    if (pieceTotal != null && pieceTotal != total) {
                                        throw IOException("The file size changed while downloading")
                                    }
                                    source = (piece.body ?: throw IOException("Empty response body")).source()
                                    continue
                                }
                                stream.write(buffer, 0, read)
                                downloaded += read

                                val now = System.currentTimeMillis()
                                if (downloaded - lastReportBytes >= 64 * 1024 ||
                                    now - lastReportTime >= 300
                                ) {
                                    if (current.isCanceled() || transfer.cancelled) return null
                                    lastReportBytes = downloaded
                                    lastReportTime = now
                                    onProgress(downloaded, totalBytes)
                                }
                            }
                        }
                        if (current.isCanceled() || transfer.cancelled) return null
                        onProgress(downloaded, totalBytes)
                        if (current.isCanceled() || transfer.cancelled) return null
                        return Result.success(saveFile)
                    } catch (e: Exception) {
                        return if (!current.isCanceled() && !transfer.cancelled) {
                            Result.failure(e)
                        } else {
                            null
                        }
                    } finally {
                        if (piece !== resp) piece.close()
                    }
                }
                if (restart) {
                    val nextPieces: PieceLog?
                    val nextFirstPiece: Int?
                    val nextCall = synchronized(transfer) {
                        if (current.isCanceled() || transfer.cancelled) return null
                        saveFile.delete()
                        PieceLog.deleteRecordAndTemps(saveFile)
                        nextPieces = chunkBytes?.takeIf { piecesAtOnce > 1 }?.let { PieceLog.load(saveFile, it, 0L) }
                        nextFirstPiece = nextPieces?.firstMissing()
                        val next = client.newCall(buildRequest(base, chunkBytes, nextPieces, nextFirstPiece, 0L))
                        transfer.remove(current)
                        if (!transfer.add(next)) return null
                        next
                    }
                    val nextResponse = try {
                        nextCall.execute()
                    } catch (e: IOException) {
                        return if (!nextCall.isCanceled() && !transfer.cancelled) {
                            Result.failure(e)
                        } else {
                            null
                        }
                    }
                    return transfer(nextCall, nextResponse, from = 0L, pieces = nextPieces, firstPiece = nextFirstPiece, restarted = true)
                }
                return null
            }
        })
    }

    private fun buildRequest(
        base: Request,
        chunkBytes: Long?,
        pieces: PieceLog?,
        firstPiece: Int?,
        from: Long,
    ): Request {
        val builder = base.newBuilder()
        when {
            pieces != null && firstPiece != null ->
                builder.header("Range", rangeFrom(firstPiece * pieces.pieceBytes, pieces.pieceBytes, pieces.total))
            chunkBytes != null -> builder.header("Range", rangeFrom(from, chunkBytes, total = null))
            from > 0 -> builder.header("Range", "bytes=$from-")
        }
        return builder.build()
    }

    /**
     * Whether a 416 answer to a request from [localLength] means the file is whole: the server's total equals the
     * length here, and no piece log exists for it. A file fetched in pieces is set to its full length before the
     * pieces arrive, so its length proves nothing.
     */
    private fun isWhole(answer: Response, saveFile: File, localLength: Long): Boolean {
        if (PieceLog.fileFor(saveFile).exists()) return false
        val total = answer.header("Content-Range")?.substringAfterLast('/', "")?.toLongOrNull() ?: return false
        return total == localLength && saveFile.exists() && saveFile.length() == localLength
    }

    /** Whether the piece record beside [saveFile] can be trusted: fetched in pieces here, and readable. */
    private fun recordUsable(saveFile: File, chunkBytes: Long?): Boolean =
        chunkBytes != null && piecesAtOnce > 1 && PieceLog.isReadable(saveFile, chunkBytes)

    override fun holdsSameBytes(
        url: String,
        saveFile: File,
        userAgent: String?,
        cookies: String?,
        referer: String?,
        expectedTotal: Long?,
    ): Boolean {
        // A record that exists but cannot be used says nothing about which bytes are there: not verifiable.
        if (PieceLog.fileFor(saveFile).exists() && !recordUsable(saveFile, chunkBytesFor(url))) return false
        val held = heldTail(url, saveFile) ?: return true // nothing held, nothing to mix up
        val request = Request.Builder().url(url)
            .header("Accept-Encoding", "identity")
            .header("Range", "bytes=${held.first}-${held.last}")
            .also { builder ->
                userAgent?.let { builder.header("User-Agent", it) }
                cookies?.let { builder.header("Cookie", it) }
                if (!referer.isNullOrBlank()) builder.header("Referer", referer)
            }
            .build()
        return try {
            client.newCall(request).execute().use { reply ->
                val header = reply.header("Content-Range")
                if (reply.code != 206 || contentRangeStart(header) != held.first || contentRangeEnd(header) != held.last) return false
                if (expectedTotal != null && contentRangeTotal(header) != expectedTotal) return false
                val expected = (held.last - held.first + 1).toInt()
                val source = reply.body?.source() ?: return false
                val fresh = source.readByteArray(expected.toLong())
                if (!source.exhausted()) return false // more than the range asked for
                val local = ByteArray(expected)
                RandomAccessFile(saveFile, "r").use {
                    it.seek(held.first)
                    it.readFully(local)
                }
                fresh.contentEquals(local)
            }
        } catch (e: IOException) {
            false
        }
    }

    /**
     * The range of [saveFile] to compare: the last [MediaDownloader.SPOT_CHECK_BYTES] of the bytes held. A file fetched
     * in pieces has gaps, so it is the end of its last whole piece. Null when nothing is held.
     */
    private fun heldTail(url: String, saveFile: File): LongRange? {
        if (!saveFile.exists()) return null
        val length = saveFile.length()
        var floor = 0L
        val end = if (PieceLog.fileFor(saveFile).exists()) {
            val pieceBytes = chunkBytesFor(url) ?: return null
            val log = PieceLog.load(saveFile, pieceBytes, length)
            val last = log.done.maxOrNull() ?: return null
            // Only inside whole pieces that run on without a gap, back from the highest one, up to the window.
            val end = minOf((last + 1) * pieceBytes, log.total ?: length, length)
            var first = last
            while (first > 0 && (first - 1) in log.done && end - first * pieceBytes < MediaDownloader.SPOT_CHECK_BYTES) first--
            floor = first * pieceBytes
            end
        } else {
            length
        }
        if (end <= floor) return null
        val start = maxOf(floor, end - MediaDownloader.SPOT_CHECK_BYTES)
        return start until end
    }

    /** Silently stop the transfer for [taskId] without blocking the caller. Partial file is preserved. */
    override fun cancel(taskId: Long) {
        val toCancel = synchronized(transfers) {
            transfers.remove(taskId)
            liveByTask[taskId]?.toList().orEmpty()
        }
        toCancel.forEach { it.cancel() }
    }

    override fun awaitIdle(taskId: Long) = awaitWorkers(taskId, all = true)

    override fun awaitStopped(taskId: Long) = awaitWorkers(taskId, all = false)

    /** Waits for the live transfers of [taskId]: [all] of them, cancelled first, or only those cancelled already. */
    private fun awaitWorkers(taskId: Long, all: Boolean) {
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(awaitIdleTimeoutMs)
        while (true) {
            val pending = synchronized(transfers) {
                if (all) transfers.remove(taskId)
                liveByTask[taskId]?.filter { all || it.cancelled }.orEmpty()
            }
            if (pending.isEmpty()) return
            pending.forEach { it.cancel() }
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
            if (remainingMs <= 0L) return
            var allIdle = true
            for (t in pending) {
                val leftMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
                if (leftMs <= 0L) {
                    allIdle = false
                    break
                }
                if (!t.awaitIdle(leftMs)) allIdle = false
                if (Thread.currentThread().isInterrupted) return
            }
            if (!allIdle) return
        }
    }

    fun cancelAll() {
        val all = synchronized(transfers) {
            transfers.clear()
            (liveByTask.values.flatten() + liveByPath.values.flatten()).distinct()
        }
        all.forEach { it.cancel() }
    }

    /**
     * Fetches the pieces [log] lacks, [piecesAtOnce] at a time, each written at its place in [saveFile]; [first]
     * is the server's answer for piece [firstIndex], already here. A piece answered with anything but its range
     * puts the rest one at a time; a piece that fails then fails the download. Runs on the first answer's thread
     * and returns once, when every piece has ended, unless the download was cancelled.
     */
    private fun fetchInPieces(
        transfer: Transfer,
        base: Request,
        first: Response,
        firstIndex: Int,
        log: PieceLog,
        saveFile: File,
        onProgress: (Long, Long?) -> Unit,
    ): Result<File>? {
        val total = contentRangeTotal(first.header("Content-Range")) ?: run {
            return if (!transfer.cancelled) {
                Result.failure(IOException("The server did not say how big the file is"))
            } else {
                null
            }
        }
        log.begin(total)
        val missing = ArrayDeque((0 until log.count(total)).filter { it != firstIndex && it !in log.done })
        val downloaded = AtomicLong(log.doneBytes())
        val failure = AtomicReference<Throwable?>(null)
        val progress = ProgressThrottle(downloaded, total, { transfer.cancelled }, onProgress)

        // Read and written only while holding [missing], or after every helper has finished.
        var oneAtATime = false

        fun fail(error: Throwable) {
            if (failure.compareAndSet(null, error)) transfer.stopCalls()
        }

        fun stopping() = transfer.cancelled || failure.get() != null

        /** Takes pieces until none are left, starting with [startIndex] when its reply [startAnswer] is already here. */
        fun fetch(startIndex: Int?, startAnswer: Response?, alone: Boolean) {
            var index = startIndex
            var answer = startAnswer
            while (true) {
                if (stopping()) {
                    answer?.close()
                    return
                }
                val piece = index ?: synchronized(missing) {
                    if (oneAtATime && !alone) null else missing.pollFirst()
                } ?: return
                val range = log.range(piece, total)
                var call: okhttp3.Call? = null
                try {
                    val reply = answer ?: run {
                        val next = client.newCall(
                            base.newBuilder().header("Range", "bytes=${range.first}-${range.last}").build()
                        )
                        if (!transfer.add(next)) return
                        call = next
                        next.execute()
                    }
                    reply.use {
                        if (reply.code != 206 || contentRangeStart(reply.header("Content-Range")) != range.first) {
                            val error = IOException("HTTP ${reply.code}: ${reply.message} for bytes ${range.first}-")
                            if (alone) {
                                fail(error)
                            } else {
                                // Anything but this range: give the piece back and fetch the rest one at a time.
                                synchronized(missing) {
                                    missing.addFirst(piece)
                                    oneAtATime = true
                                }
                            }
                            return
                        }
                        val body = reply.body ?: throw IOException("Empty response body")
                        writePiece(body.source(), saveFile, range, downloaded, progress) { stopping() }
                    }
                    if (stopping()) return
                    log.markDone(piece)
                } catch (e: Exception) {
                    if (!transfer.cancelled) fail(e)
                    return
                } finally {
                    call?.let(transfer::remove)
                }
                index = null
                answer = null
            }
        }

        val helpers = (1 until piecesAtOnce).map { n ->
            transfer.enterWorker()
            try {
                thread(name = "chaya-piece-$n", isDaemon = true) {
                    try {
                        fetch(null, null, alone = false)
                    } finally {
                        transfer.leaveWorker()
                    }
                }
            } catch (t: Throwable) {
                transfer.leaveWorker()
                throw t
            }
        }
        try {
            fetch(firstIndex, first, alone = false)
        } finally {
            helpers.forEach { helper ->
                try {
                    helper.join()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
        // A server that refused a piece's range: the rest, one at a time.
        if (oneAtATime && !stopping()) fetch(null, null, alone = true)

        if (transfer.cancelled) return null
        failure.get()?.let {
            return Result.failure(it)
        }
        if (!log.isComplete()) {
            return Result.failure(IOException("Some pieces of the file are missing"))
        }
        try {
            // A longer file left from before (a different size) is cut to this one.
            RandomAccessFile(saveFile, "rw").use { it.setLength(total) }
        } catch (e: IOException) {
            return if (!transfer.cancelled) Result.failure(e) else null
        }
        if (transfer.cancelled) return null
        log.delete()
        if (transfer.cancelled) return null
        onProgress(total, total)
        if (transfer.cancelled) return null
        return Result.success(saveFile)
    }

    /** Progress for pieces written on several threads: at most every 64 KB or 300 ms, from whichever thread. */
    private class ProgressThrottle(
        private val downloaded: AtomicLong,
        private val total: Long,
        private val stopped: () -> Boolean,
        private val onProgress: (Long, Long?) -> Unit,
    ) {
        private var lastBytes = downloaded.get()
        private var lastTime = System.currentTimeMillis()

        fun add(bytes: Int) {
            val now = downloaded.addAndGet(bytes.toLong())
            val time = System.currentTimeMillis()
            val report = synchronized(this) {
                if (now - lastBytes < 64 * 1024 && time - lastTime < 300) return@synchronized false
                lastBytes = now
                lastTime = time
                true
            }
            if (report && !stopped()) onProgress(now, total)
        }
    }

    /** Writes one piece's body at its place in [file]; fails if it ends early or [stop] says so. */
    private fun writePiece(
        source: okio.BufferedSource,
        file: File,
        range: LongRange,
        downloaded: AtomicLong,
        progress: ProgressThrottle,
        stop: () -> Boolean,
    ) {
        val expected = range.last - range.first + 1
        var written = 0L
        val buffer = ByteArray(64 * 1024)
        RandomAccessFile(file, "rw").use { out ->
            out.seek(range.first)
            while (written < expected) {
                if (stop()) return
                val read = source.read(buffer, 0, minOf(buffer.size.toLong(), expected - written).toInt())
                if (stop()) return
                if (read == -1) throw IOException("The piece at ${range.first} ended after $written of $expected bytes")
                out.write(buffer, 0, read)
                written += read
                if (stop()) return
                progress.add(read)
            }
        }
    }

    companion object {
        /** Bounded wait for retiring transfer writers to close files and exit so a hung socket cannot wedge I/O. */
        const val DEFAULT_AWAIT_IDLE_TIMEOUT_MS = 5_000L

        /** yt-dlp's piece size for YouTube, which serves one long request at about the speed of playback. */
        const val YOUTUBE_CHUNK_BYTES = 10L * 1024 * 1024

        /**
         * YouTube pieces asked for at once. One request goes at about the speed of playback; three together
         * should fill most connections, as yt-dlp's `--concurrent-fragments` does. Whether YouTube limits by
         * address rather than by connection is for a phone to show.
         */
        const val PIECES_AT_ONCE = 3

        /** The file's size from a `Content-Range: bytes a-b/total` header, when it gives one. */
        internal fun contentRangeTotal(header: String?): Long? =
            header?.substringAfterLast('/', "")?.toLongOrNull()?.takeIf { it > 0 }

        /** Where a `Content-Range: bytes a-b/total` answer ends (its last byte). */
        internal fun contentRangeEnd(header: String?): Long? =
            header?.let { Regex("""bytes\s+\d+-(\d+)""").find(it)?.groupValues?.get(1)?.toLongOrNull() }

        /** Where a `Content-Range: bytes a-b/total` answer starts. */
        internal fun contentRangeStart(header: String?): Long? =
            header?.let { Regex("""bytes\s+(\d+)-""").find(it)?.groupValues?.get(1)?.toLongOrNull() }

        /**
         * YouTube's files ([url] on googlevideo.com) are fetched in pieces, as yt-dlp does; anything else in
         * one request. Decided from the address, so a download resumed after the app was closed keeps it.
         */
        fun youTubeChunkBytes(url: String): Long? {
            val host = url.toHttpUrlOrNull()?.host ?: return null
            return YOUTUBE_CHUNK_BYTES.takeIf { host == "googlevideo.com" || host.endsWith(".googlevideo.com") }
        }

        /** The Range header for the piece starting at [from]: [size] bytes, or what is left of [total]. */
        internal fun rangeFrom(from: Long, size: Long, total: Long?): String {
            val end = from + size - 1
            return "bytes=$from-${if (total != null) minOf(end, total - 1) else end}"
        }

        /**
         * Whether [resp] is a page to read (a sign-in, "this link was used") where a file was asked for: by what the
         * server calls it and by its first characters, since some servers call every file a web page.
         */
        private fun isWebPage(resp: Response, saveFile: File): Boolean {
            if (resp.header("Content-Type")?.startsWith("text/html", ignoreCase = true) != true) return false
            if (resp.header("Content-Disposition") != null || saveFile.extension.lowercase() in WEB_PAGES) return false
            val start = resp.peekBody(512).string().trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            return start.startsWith("<!doctype html", ignoreCase = true) || start.startsWith("<html", ignoreCase = true)
        }

        private val WEB_PAGES = setOf("html", "htm", "xhtml", "mhtml")

        /** Extract filename from `Content-Disposition`; supports RFC 5987 `filename*`. */
        fun parseContentDisposition(header: String?): String? {
            if (header.isNullOrBlank()) return null
            Regex("filename\\*=(?:UTF-8|utf-8)''([^;]+)").find(header)
                ?.groupValues?.get(1)?.let { encoded ->
                    return runCatching { URLDecoder.decode(encoded.trim(), "UTF-8") }
                        .getOrNull()?.takeIf { it.isNotEmpty() }
                }
            return Regex("filename\\s*=\\s*\"?([^\";]+)\"?").find(header)
                ?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
        }
    }
}
