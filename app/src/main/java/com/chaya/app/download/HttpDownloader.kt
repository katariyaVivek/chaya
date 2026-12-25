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
import java.util.concurrent.TimeUnit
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
) : MediaDownloader {

    private val client: OkHttpClient = client.withSafeRedirects()

    /** Everything one download has open, so cancel reaches every piece on the way. */
    private class Transfer {
        private val calls = mutableSetOf<okhttp3.Call>()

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
         * Marks the download cancelled before waiting for the lock, so a restart holding it sends nothing more; returns
         * once that restart has let go of the file.
         */
        fun cancel() {
            // Before the lock: a restart holds it while it deletes the partial file, and must find this when it goes on
            cancelled = true
            stopCalls()
        }
    }

    private val transfers = mutableMapOf<Long, Transfer>()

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

        val transfer = Transfer()
        synchronized(transfers) { transfers.put(taskId, transfer) }?.cancel()

        val chunkBytes: Long?
        val from: Long
        val pieces: PieceLog?
        val firstPiece: Int?
        val call: okhttp3.Call
        try {
            saveFile.parentFile?.mkdirs()
            chunkBytes = chunkBytesFor(url)
            // A record of pieces that cannot be used (unreadable, another piece size, or not fetched in pieces any more)
            // leaves a file whose length proves nothing, since pieces are written at their place beyond a gap: start over.
            from = if (PieceLog.fileFor(saveFile).exists() && !recordUsable(saveFile, chunkBytes)) {
                saveFile.delete()
                PieceLog.fileFor(saveFile).delete()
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
                release(taskId, transfer)
                return
            }
        } catch (t: Throwable) {
            release(taskId, transfer)
            throw t
        }

        call.enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: IOException) {
                release(taskId, transfer)
                // Silent when cancelled — manager owns the state machine.
                if (call.isCanceled() || transfer.cancelled) return
                onComplete(Result.failure(e))
            }

            // The call stays registered until its body is fully read: it used to be dropped as soon as
            // the headers arrived, so a pause, cancel or delete during the transfer found nothing to
            // cancel and the body kept streaming into the file, then reported success.
            override fun onResponse(call: okhttp3.Call, response: Response) {
                try {
                    transfer(call, response, from, pieces, firstPiece)
                } catch (e: IOException) {
                    // Lost while the start of the answer was looked at. OkHttp only logs what is thrown here.
                    if (!call.isCanceled() && !transfer.cancelled) onComplete(Result.failure(e))
                } finally {
                    release(taskId, transfer)
                }
            }

            private fun transfer(
                call: okhttp3.Call,
                response: Response,
                from: Long,
                pieces: PieceLog?,
                firstPiece: Int?,
                restarted: Boolean = false,
            ) {
                // The call fetching right now: a download fetched in pieces moves on to a new call for each one.
                var current = call
                var restart = false
                response.use { resp ->
                    if (current.isCanceled() || transfer.cancelled) return

                    if (resp.code == 416 && from > 0 && isWhole(resp, saveFile, from)) {
                        // Asked for bytes past the end of a file that is all here: nothing is left to fetch.
                        onProgress(from, from)
                        if (current.isCanceled() || transfer.cancelled) return
                        onComplete(Result.success(saveFile))
                        return
                    }

                    if (resp.code == 416 && !restarted && (from > 0 || PieceLog.fileFor(saveFile).exists())) {
                        // Range no longer fits the remote file (or its piece log is stale): clear it and start once from byte 0.
                        restart = true
                        return@use
                    }

                    if (!resp.isSuccessful) {
                        if (!current.isCanceled() && !transfer.cancelled) {
                            onComplete(Result.failure(IOException("HTTP ${resp.code}: ${resp.message}")))
                        }
                        return
                    }

                    // Anything but a 206 is written from the start, over what is here
                    if ((from == 0L || resp.code != 206) && isWebPage(resp, saveFile)) {
                        if (!current.isCanceled() && !transfer.cancelled) onComplete(Result.failure(WebPageInsteadException()))
                        return
                    }

                    if (pieces != null && firstPiece != null) {
                        if (resp.code == 206) {
                            onMeta?.invoke(parseContentDisposition(resp.header("Content-Disposition")))
                            if (current.isCanceled() || transfer.cancelled) return
                            fetchInPieces(transfer, base, resp, firstPiece, pieces, saveFile, onProgress, onComplete)
                            return
                        }
                        // The server sends the whole file whatever was asked: written from the start, below.
                        pieces.delete()
                    }

                    if (resp.code == 206 && contentRangeStart(resp.header("Content-Range")) != from) {
                        // Not the bytes asked for: they cannot be appended to what is here.
                        if (from == 0L) {
                            if (!current.isCanceled() && !transfer.cancelled) {
                                onComplete(Result.failure(IOException("The server answered a different range than asked for")))
                            }
                            return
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
                        if (!current.isCanceled() && !transfer.cancelled) {
                            onComplete(Result.failure(IOException("Empty response body")))
                        }
                        return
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
                    if (current.isCanceled() || transfer.cancelled) return

                    val append = resumed
                    var downloaded = if (resumed) from else 0L

                    val buffer = ByteArray(64 * 1024)
                    var lastReportBytes = downloaded
                    var lastReportTime = System.currentTimeMillis()
                    var piece = resp
                    var source = body.source()

                    try {
                        FileOutputStream(saveFile, append).use { stream ->
                            while (true) {
                                if (current.isCanceled() || transfer.cancelled) return  // silent cancel
                                val read = source.read(buffer)
                                if (current.isCanceled() || transfer.cancelled) return  // silent cancel
                                if (read == -1) {
                                    val total = totalBytes
                                    if (pieceBytes == null || total == null || downloaded >= total) break
                                    // This piece is done; ask for the next one on a call cancel can reach.
                                    if (piece !== resp) piece.close()
                                    val next = client.newCall(
                                        base.newBuilder().header("Range", rangeFrom(downloaded, pieceBytes, total)).build()
                                    )
                                    transfer.remove(current)
                                    if (!transfer.add(next)) return  // cancelled between pieces
                                    current = next
                                    piece = next.execute()
                                    if (current.isCanceled() || transfer.cancelled) return
                                    if (piece.code != 206) {
                                        throw IOException("HTTP ${piece.code}: ${piece.message} for bytes $downloaded-")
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
                                    if (current.isCanceled() || transfer.cancelled) return
                                    lastReportBytes = downloaded
                                    lastReportTime = now
                                    onProgress(downloaded, totalBytes)
                                }
                            }
                        }
                        if (current.isCanceled() || transfer.cancelled) return
                        onProgress(downloaded, totalBytes)
                        if (current.isCanceled() || transfer.cancelled) return
                        onComplete(Result.success(saveFile))
                    } catch (e: Exception) {
                        if (!current.isCanceled() && !transfer.cancelled) {
                            onComplete(Result.failure(e))
                        }
                    } finally {
                        if (piece !== resp) piece.close()
                    }
                }
                if (restart) {
                    val nextPieces: PieceLog?
                    val nextFirstPiece: Int?
                    val nextCall = synchronized(transfer) {
                        if (current.isCanceled() || transfer.cancelled) return
                        saveFile.delete()
                        val record = PieceLog.fileFor(saveFile)
                        record.delete()
                        File(record.path + ".tmp").delete()
                        nextPieces = chunkBytes?.takeIf { piecesAtOnce > 1 }?.let { PieceLog.load(saveFile, it, 0L) }
                        nextFirstPiece = nextPieces?.firstMissing()
                        val next = client.newCall(buildRequest(base, chunkBytes, nextPieces, nextFirstPiece, 0L))
                        transfer.remove(current)
                        if (!transfer.add(next)) return
                        next
                    }
                    val nextResponse = try {
                        nextCall.execute()
                    } catch (e: IOException) {
                        if (!nextCall.isCanceled() && !transfer.cancelled) {
                            onComplete(Result.failure(e))
                        }
                        return
                    }
                    transfer(nextCall, nextResponse, from = 0L, pieces = nextPieces, firstPiece = nextFirstPiece, restarted = true)
                }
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

    /** Silently stop the transfer for [taskId]. Partial file is preserved. */
    override fun cancel(taskId: Long) {
        synchronized(transfers) { transfers.remove(taskId) }?.cancel()
    }

    fun cancelAll() {
        val all = synchronized(transfers) { transfers.values.toList().also { transfers.clear() } }
        all.forEach { it.cancel() }
    }

    /** Forgets [transfer] once it has ended, unless a resume has already started a newer one for [taskId]. */
    private fun release(taskId: Long, transfer: Transfer) {
        synchronized(transfers) {
            if (transfers[taskId] === transfer) transfers.remove(taskId)
        }
    }

    /**
     * Fetches the pieces [log] lacks, [piecesAtOnce] at a time, each written at its place in [saveFile]; [first]
     * is the server's answer for piece [firstIndex], already here. A piece answered with anything but its range
     * puts the rest one at a time; a piece that fails then fails the download. Runs on the first answer's thread
     * and reports once, when every piece has ended, unless the download was cancelled.
     */
    private fun fetchInPieces(
        transfer: Transfer,
        base: Request,
        first: Response,
        firstIndex: Int,
        log: PieceLog,
        saveFile: File,
        onProgress: (Long, Long?) -> Unit,
        onComplete: (Result<File>) -> Unit,
    ) {
        val total = contentRangeTotal(first.header("Content-Range")) ?: run {
            if (!transfer.cancelled) {
                onComplete(Result.failure(IOException("The server did not say how big the file is")))
            }
            return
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
            thread(name = "chaya-piece-$n", isDaemon = true) { fetch(null, null, alone = false) }
        }
        fetch(firstIndex, first, alone = false)
        helpers.forEach { it.join() }
        // A server that refused a piece's range: the rest, one at a time.
        if (oneAtATime && !stopping()) fetch(null, null, alone = true)

        if (transfer.cancelled) return
        failure.get()?.let {
            onComplete(Result.failure(it))
            return
        }
        if (!log.isComplete()) {
            onComplete(Result.failure(IOException("Some pieces of the file are missing")))
            return
        }
        try {
            // A longer file left from before (a different size) is cut to this one.
            RandomAccessFile(saveFile, "rw").use { it.setLength(total) }
        } catch (e: IOException) {
            if (!transfer.cancelled) onComplete(Result.failure(e))
            return
        }
        if (transfer.cancelled) return
        log.delete()
        if (transfer.cancelled) return
        onProgress(total, total)
        if (transfer.cancelled) return
        onComplete(Result.success(saveFile))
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
