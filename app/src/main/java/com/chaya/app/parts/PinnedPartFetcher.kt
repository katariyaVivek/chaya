package com.chaya.app.parts

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.coroutines.coroutineContext

/**
 * One downloadable app part, pinned by exact byte size and SHA-256 for both its archive ([jarSize], [jarSha256])
 * and the file extracted from it ([fileSize], [fileSha256]).
 */
data class PinnedPart(
    val id: String,
    val label: String,
    val url: String,
    val jarSize: Long,
    val jarSha256: String,
    val zipEntry: String,
    val fileName: String,
    val fileSize: Long,
    val fileSha256: String,
) {
    /** Approximate download size in whole megabytes, e.g. "6 MB". */
    val downloadMegabytes: String get() = megabytesOf(jarSize)

    /** Free space needed on disk while downloading and unpacking: the archive plus its unpacked file. */
    val requiredFreeBytes: Long get() = jarSize + fileSize
}

/**
 * Why a pinned part could not be fetched or verified, in plain words for the row.
 * Storage-full errors propagate with an ENOSPC / "no space left" cause so [DownloadError.from] maps them to
 * [DownloadError.StorageFull].
 */
class PartFetchException(
    message: String,
    val retryable: Boolean = true,
    cause: Throwable? = null,
) : IOException(message, cause) {
    companion object {
        fun offline(label: String, downloadBytes: Long): PartFetchException = PartFetchException(
            "Connect to the internet once to get $label (${megabytesOf(downloadBytes)}), then try again.",
            retryable = true,
        )

        fun damaged(label: String, cause: Throwable? = null): PartFetchException = PartFetchException(
            "What arrived for $label wasn't what Chaya expected, so it wasn't kept. Try again.",
            retryable = true,
            cause = cause,
        )

        fun interrupted(label: String, cause: Throwable? = null): PartFetchException = PartFetchException(
            "Getting $label stopped part-way. Try again to carry on.",
            retryable = true,
            cause = cause,
        )
    }
}

/** Rounds [bytes] to the nearest whole decimal megabyte, e.g. "6 MB". */
internal fun megabytesOf(bytes: Long): String = "${((bytes + 500_000L) / 1_000_000L).coerceAtLeast(1L)} MB"

/**
 * Fetches pinned app parts on demand over HTTPS, resumes partial transfers with HTTP `Range`, coalesces concurrent
 * requests for the same part into a single HTTP transfer, verifies both archive and extracted file by exact byte size
 * and SHA-256, and marks the stored file read-only before returning it.
 */
class PinnedPartFetcher(
    private val dir: File,
    client: OkHttpClient = defaultClient(),
    private val allowInsecureLoopbackForTests: Boolean = false,
) {
    private val httpClient: OkHttpClient = if (!client.followSslRedirects) {
        client
    } else {
        client.newBuilder()
            .followSslRedirects(false)
            .build()
    }

    private val flightScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val flightLock = Any()
    private val flights = HashMap<String, Flight>()

    /** One for each part: a stopped transfer lets go of the partial file before the next one writes to it. */
    private val turns = ConcurrentHashMap<String, Mutex>()

    private class Flight(
        val job: Deferred<File>,
        val listeners: CopyOnWriteArrayList<(Long, Long) -> Unit>,
        var waiters: Int = 0,
        @Volatile var lastProgress: Pair<Long, Long>? = null,
    )

    /** Where the verified extracted file for [part] lives in private app storage. */
    fun targetFile(part: PinnedPart): File = File(dir, part.fileName)

    /** Where the in-progress archive transfer for [part] lives while downloading. */
    internal fun partialArchive(part: PinnedPart): File = File(dir, "${part.id}.jar.part")

    /** Fast check (no hashing) for whether [part] appears to be stored already. */
    fun isInstalledFast(part: PinnedPart): Boolean {
        val file = targetFile(part)
        return file.isFile && file.length() == part.fileSize
    }

    internal fun waiterCount(partId: String): Int = synchronized(flightLock) { flights[partId]?.waiters ?: 0 }

    /**
     * Ensures [part] is present in private storage, verified against its pinned size and SHA-256, and marked
     * read-only. Re-verifies an already-stored file on every call without touching the network when it matches.
     *
     * Concurrent callers for the same [PinnedPart.id] share one in-flight download and all hear [onProgress].
     * Cancelling one caller stops only its wait; if no waiters remain, the in-flight HTTP call is cancelled cleanly
     * and any partial bytes stay on disk for `Range` resume on the next attempt.
     */
    suspend fun ensureReady(
        part: PinnedPart,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): File {
        // Re-verify an existing file before returning it, without touching the network.
        val existing = withContext(Dispatchers.IO) { verifiedExisting(part) }
        if (existing != null) return existing

        val flight = synchronized(flightLock) {
            val current = flights[part.id]?.takeIf { !it.job.isCompleted }
            if (current != null) {
                current.waiters++
                current.listeners.add(onProgress)
                current.lastProgress?.let { (done, total) -> onProgress(done, total) }
                current
            } else {
                val listeners = CopyOnWriteArrayList<(Long, Long) -> Unit>()
                listeners.add(onProgress)
                lateinit var created: Flight
                val job = flightScope.async {
                    try {
                        turns.getOrPut(part.id, ::Mutex).withLock {
                            fetchAndVerify(part) { done, total ->
                                created.lastProgress = done to total
                                for (listener in listeners) {
                                    listener(done, total)
                                }
                            }
                        }
                    } finally {
                        synchronized(flightLock) {
                            if (flights[part.id] === created) flights.remove(part.id)
                        }
                    }
                }
                created = Flight(job = job, listeners = listeners, waiters = 1)
                flights[part.id] = created
                created
            }
        }

        return try {
            flight.job.await()
        } finally {
            flight.listeners.remove(onProgress)
            val cancelFlight = synchronized(flightLock) {
                flight.waiters--
                if (flight.waiters <= 0 && !flight.job.isCompleted) {
                    if (flights[part.id] === flight) flights.remove(part.id)
                    true
                } else {
                    false
                }
            }
            if (cancelFlight) flight.job.cancel()
        }
    }

    private fun verifiedExisting(part: PinnedPart): File? {
        val file = targetFile(part)
        if (!file.isFile) return null
        if (file.length() == part.fileSize && sha256(file) == part.fileSha256) {
            file.setReadOnly()
            return file
        }
        // Stored file was tampered with or truncated: delete it so it is never loaded.
        file.setWritable(true)
        file.delete()
        return null
    }

    private suspend fun fetchAndVerify(
        part: PinnedPart,
        onProgress: (Long, Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        verifiedExisting(part)?.let { return@withContext it }

        validateUrl(part.url)
        dir.mkdirs()

        val jarPart = partialArchive(part)
        if (jarPart.length() > part.jarSize) jarPart.delete()

        if (jarPart.length() < part.jarSize) {
            downloadArchive(part, jarPart, onProgress)
        }

        if (jarPart.length() != part.jarSize || sha256(jarPart) != part.jarSha256) {
            jarPart.delete()
            throw PartFetchException.damaged(part.label)
        }

        val finalFile = extractAndVerify(part, jarPart)
        jarPart.delete()
        finalFile
    }

    private suspend fun downloadArchive(
        part: PinnedPart,
        jarPart: File,
        onProgress: (Long, Long) -> Unit,
    ) {
        val from = jarPart.length()
        val request = Request.Builder()
            .url(part.url)
            .apply { if (from > 0L) header("Range", "bytes=$from-") }
            .build()
        val call: Call = httpClient.newCall(request)
        // The read below blocks its thread, so only closing the call ends it when nobody waits any more
        coroutineScope {
            val closer = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    call.cancel()
                }
            }
            try {
                receive(call, part, jarPart, from, onProgress)
            } finally {
                closer.cancel()
            }
        }
    }

    private suspend fun receive(
        call: Call,
        part: PinnedPart,
        jarPart: File,
        from: Long,
        onProgress: (Long, Long) -> Unit,
    ) {
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    if (response.code == 416) jarPart.delete()
                    throw PartFetchException(
                        "Couldn't get ${part.label} (HTTP ${response.code}). Try again.",
                        retryable = true,
                    )
                }
                val append = from > 0L && response.code == 206
                val startOffset = if (append) from else 0L
                val body = response.body ?: throw PartFetchException.interrupted(part.label)
                val contentLength = body.contentLength()
                if (contentLength >= 0L && contentLength > part.jarSize - startOffset) {
                    jarPart.delete()
                    throw PartFetchException.damaged(part.label)
                }
                var exceeded = false
                FileOutputStream(jarPart, append).use { out ->
                    var done = startOffset
                    if (done > 0L) onProgress(done, part.jarSize)
                    val buffer = ByteArray(64 * 1024)
                    body.byteStream().use { input ->
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            coroutineContext.ensureActive()
                            if (read.toLong() > part.jarSize - done) {
                                exceeded = true
                                break
                            }
                            out.write(buffer, 0, read)
                            done += read
                            onProgress(done, part.jarSize)
                        }
                    }
                }
                if (exceeded) {
                    jarPart.delete()
                    throw PartFetchException.damaged(part.label)
                }
            }
        } catch (e: CancellationException) {
            // Partial bytes stay on disk so the next attempt resumes from where it stopped.
            throw e
        } catch (e: PartFetchException) {
            throw e
        } catch (e: IOException) {
            coroutineContext.ensureActive()
            if (isStorageFull(e)) throw e
            if (isOffline(e)) throw PartFetchException.offline(part.label, part.jarSize)
            throw PartFetchException.interrupted(part.label, e)
        }
    }

    private fun extractAndVerify(part: PinnedPart, jarPart: File): File {
        val tempFile = File(dir, "${part.fileName}.tmp")
        tempFile.delete()
        try {
            ZipFile(jarPart).use { zip ->
                val entry = zip.getEntry(part.zipEntry)
                    ?: throw PartFetchException.damaged(part.label)
                var extracted = 0L
                val buffer = ByteArray(64 * 1024)
                zip.getInputStream(entry).use { input ->
                    FileOutputStream(tempFile).use { out ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read.toLong() > part.fileSize - extracted) {
                                throw PartFetchException.damaged(part.label)
                            }
                            out.write(buffer, 0, read)
                            extracted += read
                        }
                    }
                }
            }
            if (tempFile.length() != part.fileSize || sha256(tempFile) != part.fileSha256) {
                throw PartFetchException.damaged(part.label)
            }
            val finalFile = targetFile(part)
            if (finalFile.exists()) {
                finalFile.setWritable(true)
                finalFile.delete()
            }
            if (!tempFile.renameTo(finalFile)) {
                throw PartFetchException("Chaya couldn't keep ${part.label}. Try again.", retryable = true)
            }
            finalFile.setReadOnly()
            return finalFile
        } catch (e: Throwable) {
            tempFile.delete()
            if (e is PartFetchException || isStorageFull(e)) throw e
            throw PartFetchException.damaged(part.label, e)
        }
    }

    private fun validateUrl(url: String) {
        val parsed = url.toHttpUrlOrNull()
            ?: throw PartFetchException("Chaya couldn't read the address for this part.", retryable = false)
        if (parsed.isHttps) return
        val loopback = parsed.host == "127.0.0.1" || parsed.host == "localhost" || parsed.host == "::1"
        if (allowInsecureLoopbackForTests && loopback) return
        throw PartFetchException("Chaya only fetches parts over HTTPS.", retryable = false)
    }

    companion object {
        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        private fun isStorageFull(throwable: Throwable): Boolean {
            var current: Throwable? = throwable
            while (current != null) {
                val msg = current.message?.lowercase() ?: ""
                if ("enospc" in msg || "no space left" in msg) return true
                current = current.cause
            }
            return false
        }

        private fun isOffline(throwable: Throwable): Boolean {
            var current: Throwable? = throwable
            while (current != null) {
                if (current is java.net.UnknownHostException || current is java.net.ConnectException) return true
                current = current.cause
            }
            return false
        }

        private fun defaultClient() = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followSslRedirects(false)
            .build()
    }
}
