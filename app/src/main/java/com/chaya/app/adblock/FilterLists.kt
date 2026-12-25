package com.chaya.app.adblock

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.chaya.app.adblock.engine.DomainResolver
import com.chaya.app.adblock.engine.FilterEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

/**
 * The ad lists Chaya blocks with: EasyList (ads) and EasyPrivacy (trackers), uBlock Origin's own lists beside them
 * (its filters, badware, privacy, quick fixes and unbreak), which stop the pop-ups, pop-unders and video ads EasyList
 * leaves to them, Peter Lowe's list of ad servers and AdGuard's list of mobile ads. EasyList and EasyPrivacy ship
 * inside the app, so blocking works from the first page and offline; the others are fetched the first time the
 * browser opens (they are not shipped), each from its own site. About once a week Chaya fetches fresh copies of all
 * of them; a fetch sends nothing about the person (no cookies, no history) and a copy that does not look like the
 * list is thrown away.
 *
 * uBlock Origin keeps most of its rules in sub-lists its lists name (`!#include filters-2024.txt`); those are fetched
 * from the same folder with the list and saved inside it, where the line naming them was.
 */
class FilterLists(
    /** Where fetched copies are kept; a fetched copy is used instead of the one in the app. */
    private val dir: File,
    /** Opens the copy shipped in the app, by file name. */
    private val openBundled: (String) -> InputStream,
    private val prefs: SharedPreferences,
    client: OkHttpClient = defaultClient(),
    private val clock: () -> Long = System::currentTimeMillis,
    val sources: List<Source> = DEFAULT_SOURCES,
    /** Requires HTTPS for list and sub-list URLs and redirects; disable only in tests against a local cleartext server. */
    private val requireHttps: Boolean = true,
) {
    private val httpClient: OkHttpClient = if (!client.followRedirects && !client.followSslRedirects) {
        client
    } else {
        client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
    /**
     * One list: [fileName] in [dir], fetched from [url], and in the app's assets under `adblock/` when [bundled].
     * A fetched copy has at least [minRules] lines. A [trusted] list (uBlock Origin's own) may use the scriptlets
     * uBlock keeps for its own lists (`trusted-...`), which rewrite what a page reads.
     */
    data class Source(
        val title: String,
        val fileName: String,
        val url: String,
        val bundled: Boolean = true,
        val minRules: Int = MIN_RULES,
        val trusted: Boolean = false,
    )

    /** Reads every list, the fetched copy where there is one, into a new engine. Slow (a second or two): not on the main thread. */
    fun buildEngine(resolver: DomainResolver): FilterEngine {
        val builder = FilterEngine.Builder(resolver)
        for (source in sources) {
            val fetched = File(dir, source.fileName)
            val stream = when {
                fetched.isFile -> fetched.inputStream()
                source.bundled -> openBundled(source.fileName)
                else -> continue // not fetched yet
            }
            builder.trusted = source.trusted
            stream.bufferedReader().useLines { builder.addAll(it) }
        }
        return builder.build()
    }

    /** When the lists were last fetched, or null while the copies shipped in the app are in use. */
    fun lastUpdated(): Long? = prefs.getLong(KEY_UPDATED, 0L).takeIf { it > 0 }

    /**
     * Whether it is time to fetch: a week since the last fetch, a list that ships without a copy has none yet, or the
     * copies were fetched the way an older Chaya fetched them (uBlock's without their sub-lists); and not within hours
     * of a failed try.
     */
    fun isUpdateDue(): Boolean {
        val now = clock()
        val updated = prefs.getLong(KEY_UPDATED, 0L)
        val tried = prefs.getLong(KEY_TRIED, 0L)
        val missing = sources.any { !it.bundled && !File(dir, it.fileName).isFile }
        val outdated = updated > 0 && prefs.getInt(KEY_FORMAT, 1) < FORMAT
        return (missing || outdated || now - updated >= UPDATE_EVERY_MILLIS) && now - tried >= RETRY_AFTER_MILLIS
    }

    /**
     * Fetches fresh copies of every list when [isUpdateDue]. Returns true when new copies were saved, so the
     * engine should be rebuilt; false when nothing was due or the fetch failed (the copies in use stay).
     */
    suspend fun updateIfDue(): Boolean = withContext(Dispatchers.IO) {
        if (!isUpdateDue()) return@withContext false
        prefs.edit { putLong(KEY_TRIED, clock()) }
        dir.mkdirs()
        // Every list is fetched before any is replaced: a list from this week beside one from last week could
        // disagree about their exceptions.
        val created = Collections.synchronizedList(ArrayList<File>())
        val fetched = try {
            val semaphore = Semaphore(MAX_CONCURRENCY)
            coroutineScope {
                sources.map { source ->
                    async {
                        val temp = fetch(source, semaphore)
                        created += temp
                        source to temp
                    }
                }.awaitAll()
            }
        } catch (e: CancellationException) {
            created.forEach { it.delete() }
            throw e
        } catch (e: Exception) {
            created.forEach { it.delete() }
            return@withContext false
        }
        val saved = fetched.all { (source, temp) -> temp.renameTo(File(dir, source.fileName)) }
        fetched.forEach { it.second.delete() }
        if (saved) {
            prefs.edit {
                putLong(KEY_UPDATED, clock())
                putInt(KEY_FORMAT, FORMAT)
            }
        }
        saved
    }

    /** Fetches [source] with the sub-lists it includes, into one file beside where it will be kept. */
    private suspend fun fetch(source: Source, semaphore: Semaphore): File {
        val temp = File(dir, source.fileName + ".download")
        val parts = Collections.synchronizedList(ArrayList<File>())
        try {
            download(source.url, temp, semaphore)
            if (!looksLikeList(temp, source.minRules)) throw IOException("${source.fileName} is not an ad list")
            val names = temp.bufferedReader().useLines { lines -> lines.mapNotNull(::includeOf).distinct().toList() }
            if (names.isEmpty()) return temp
            if (names.size > MAX_INCLUDES) throw IOException("${source.fileName} includes too many lists")
            val base = source.url.toHttpUrlOrNull() ?: throw IOException("${source.url} is not an address")
            val resolved = names.map { name ->
                // A name with no folder in it resolves beside the list, on its own server, as uBlock Origin resolves it.
                val url = base.resolve(name)?.takeIf { it.host == base.host } ?: throw IOException("$name is elsewhere")
                name to url.toString()
            }
            val fetched = coroutineScope {
                resolved.map { (name, url) ->
                    async {
                        val part = File(dir, "${source.fileName}.$name.download")
                        parts += part
                        download(url, part, semaphore)
                        if (!looksLikeList(part, minRules = 1)) throw IOException("$name is not an ad list")
                        name to part
                    }
                }.awaitAll().toMap()
            }
            val joined = File(dir, source.fileName + ".joined")
            parts += joined
            joined.bufferedWriter().use { out ->
                temp.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        val part = includeOf(line)?.let(fetched::get)
                        if (part == null) {
                            out.write(line)
                            out.newLine()
                            continue
                        }
                        // One level, as uBlock Origin reads them: a sub-list's own includes are left out.
                        part.bufferedReader().useLines { inner ->
                            inner.filter { includeOf(it) == null }.forEach { out.write(it); out.newLine() }
                        }
                    }
                }
            }
            if (!joined.renameTo(temp)) throw IOException("Could not save ${source.fileName}")
            return temp
        } catch (e: Exception) {
            temp.delete()
            throw e
        } finally {
            parts.forEach { it.delete() }
        }
    }

    private suspend fun download(url: String, into: File, semaphore: Semaphore) {
        var currentUrl = url.toHttpUrlOrNull() ?: throw IOException("Invalid URL: $url")
        if (requireHttps && !currentUrl.isHttps) {
            throw IOException("Refused cleartext URL: ${currentUrl.scheme}://${currentUrl.host}")
        }
        semaphore.withPermit {
            var redirects = 0
            while (true) {
                val request = Request.Builder().url(currentUrl).header("Cache-Control", "no-cache").build()
                val call = httpClient.newCall(request)
                val response = suspendCancellableCoroutine { cont ->
                    cont.invokeOnCancellation { call.cancel() }
                    call.enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            if (cont.isActive) cont.resumeWithException(e)
                        }

                        override fun onResponse(call: Call, response: Response) {
                            if (cont.isActive) {
                                cont.resume(response) { _, res, _ -> res.close() }
                            } else {
                                response.close()
                            }
                        }
                    })
                }
                val handle = currentCoroutineContext()[Job]?.invokeOnCompletion { if (it != null) call.cancel() }
                val nextUrl = try {
                    response.use { res ->
                        if (res.code in REDIRECT_CODES) {
                            val location = res.header("Location")?.trim()
                            if (location.isNullOrEmpty()) {
                                throw IOException("HTTP ${res.code} without Location for $currentUrl")
                            }
                            if (redirects >= MAX_REDIRECTS) {
                                throw IOException("Too many redirects (exceeded $MAX_REDIRECTS) for $url")
                            }
                            val target = currentUrl.resolve(location)
                                ?: throw IOException("Blocked redirect to invalid URL for $url")
                            if ((requireHttps && !target.isHttps) || (currentUrl.isHttps && !target.isHttps)) {
                                throw IOException("Blocked insecure redirect to ${target.scheme}://${target.host}")
                            }
                            target
                        } else {
                            if (!res.isSuccessful) throw IOException("HTTP ${res.code} for $currentUrl")
                            if (requireHttps && !res.request.url.isHttps) {
                                throw IOException("Refused non-HTTPS response for $url")
                            }
                            val body = res.body ?: throw IOException("Empty response for $currentUrl")
                            if (body.contentLength() > MAX_BYTES) {
                                throw IOException("Response exceeded $MAX_BYTES bytes for $currentUrl")
                            }
                            try {
                                var total = 0L
                                body.byteStream().use { input ->
                                    into.outputStream().use { output ->
                                        val buffer = ByteArray(64 * 1024)
                                        while (true) {
                                            val read = input.read(buffer)
                                            if (read < 0) break
                                            total += read
                                            if (total > MAX_BYTES) {
                                                throw IOException("Response exceeded $MAX_BYTES bytes for $currentUrl")
                                            }
                                            output.write(buffer, 0, read)
                                        }
                                    }
                                }
                            } catch (e: Exception) {
                                into.delete()
                                throw e
                            }
                            null
                        }
                    }
                } finally {
                    handle?.dispose()
                }
                if (nextUrl == null) return@withPermit
                currentUrl = nextUrl
                redirects++
            }
        }
    }

    companion object {
        const val KEY_UPDATED = "adblock_lists_updated"
        const val KEY_TRIED = "adblock_lists_tried"
        const val KEY_FORMAT = "adblock_lists_format"

        /** How the copies on the phone were fetched: 2 once uBlock's lists come with their sub-lists. */
        const val FORMAT = 2

        /** Most filter list and sub-list requests kept in flight at once during an update. */
        internal const val MAX_CONCURRENCY = 6

        /** A list bigger than this is not one (EasyList is about 2 MB). */
        internal const val MAX_BYTES = 32L * 1024 * 1024

        /** Most redirect hops followed for one list or sub-list request. */
        internal const val MAX_REDIRECTS = 5

        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

        /** More sub-lists than this in one list means something other than uBlock Origin's lists. */
        private const val MAX_INCLUDES = 32
        private val INCLUDE = Regex("""^!#include\s+([A-Za-z0-9][A-Za-z0-9._-]*\.txt)\s*$""")

        /** The sub-list a line includes (`!#include filters-2024.txt`), or null; only a name in the list's own folder. */
        internal fun includeOf(line: String): String? = INCLUDE.matchEntire(line.trim())?.groupValues?.get(1)
        const val UPDATE_EVERY_MILLIS = 7L * 24 * 60 * 60 * 1000
        const val RETRY_AFTER_MILLIS = 6L * 60 * 60 * 1000

        /** Fewer rules than this means a cut-off or wrong file, not a real copy of the list. */
        const val MIN_RULES = 1_000

        /** Where uBlock Origin publishes its lists, as its own updater fetches them. */
        private const val UBLOCK = "https://ublockorigin.github.io/uAssets/filters"

        /** Peter Lowe's list in Adblock Plus form, as uBlock Origin fetches it. */
        private const val PGL = "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=adblockplus&showintro=1&mimetype=plaintext"

        val DEFAULT_SOURCES = listOf(
            Source("EasyList", "easylist.txt", "https://easylist.to/easylist/easylist.txt"),
            Source("EasyPrivacy", "easyprivacy.txt", "https://easylist.to/easylist/easyprivacy.txt"),
            Source("uBlock filters", "ublock-filters.txt", "$UBLOCK/filters.txt", bundled = false, trusted = true),
            Source("uBlock filters – Badware risks", "ublock-badware.txt", "$UBLOCK/badware.txt", bundled = false, trusted = true),
            Source("uBlock filters – Privacy", "ublock-privacy.txt", "$UBLOCK/privacy.txt", bundled = false, trusted = true),
            Source("uBlock filters – Quick fixes", "ublock-quick-fixes.txt", "$UBLOCK/quick-fixes.txt", bundled = false, minRules = 100, trusted = true),
            Source("uBlock filters – Unbreak", "ublock-unbreak.txt", "$UBLOCK/unbreak.txt", bundled = false, trusted = true),
            Source("Peter Lowe's Ad and tracking server list", "pgl-adservers.txt", PGL, bundled = false),
            // AdGuard's build of it for uBlock Origin, in the syntax Chaya reads.
            Source("AdGuard Mobile Ads", "adguard-mobile.txt", "https://filters.adtidy.org/extension/ublock/filters/11.txt", bundled = false),
            // EasyList's companion for sites in India's languages, as Brave and uBlock Origin add a region's list.
            Source("IndianList", "indianlist.txt", "https://easylist-downloads.adblockplus.org/indianlist.txt", bundled = false),
            // The sign-up, notification and "turn off your ad blocker" boxes pages lay over themselves.
            Source("AdGuard Popups", "adguard-popups.txt", "https://filters.adtidy.org/extension/ublock/filters/19.txt", bundled = false),
        )

        fun from(context: Context) = FilterLists(
            dir = File(context.filesDir, "adblock"),
            openBundled = { name -> context.assets.open("adblock/$name") },
            prefs = context.getSharedPreferences("chaya_prefs", Context.MODE_PRIVATE),
        )

        /**
         * An ad list: an Adblock Plus header (`[Adblock Plus 2.0]`, `![Adblock Plus 2.0]` in AdGuard's) or uBlock
         * Origin's (`! Title: ...`), then at least [minRules] lines.
         */
        internal fun looksLikeList(file: File, minRules: Int = MIN_RULES): Boolean {
            val header = file.bufferedReader().use { it.readLine() }.orEmpty().removePrefix("\uFEFF").removePrefix("!")
            if (!header.startsWith("[Adblock Plus") && !header.startsWith(" Title:")) return false
            return file.bufferedReader().useLines { lines ->
                lines.drop(1).filter { it.isNotBlank() }.take(minRules).count() >= minRules
            }
        }

        private fun defaultClient() = OkHttpClient.Builder()
            .dispatcher(Dispatcher().apply { maxRequestsPerHost = MAX_CONCURRENCY })
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}

/** Sites by the public suffix list OkHttp carries: www.bbc.co.uk → bbc.co.uk. */
object PublicSuffixSites : DomainResolver {
    override fun siteOf(host: String): String =
        "https://$host/".toHttpUrlOrNull()?.topPrivateDomain() ?: host
}
