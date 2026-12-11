package com.chaya.app.adblock

import android.content.Context
import android.content.SharedPreferences
import com.chaya.app.adblock.engine.DomainResolver
import com.chaya.app.adblock.engine.FilterEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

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
    private val client: OkHttpClient = defaultClient(),
    private val clock: () -> Long = System::currentTimeMillis,
    val sources: List<Source> = DEFAULT_SOURCES,
) {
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
        prefs.edit().putLong(KEY_TRIED, clock()).apply()
        dir.mkdirs()
        // Every list is fetched before any is replaced: a list from this week beside one from last week could
        // disagree about their exceptions.
        val fetched = ArrayList<Pair<Source, File>>()
        try {
            for (source in sources) fetched += source to fetch(source)
        } catch (e: CancellationException) {
            fetched.forEach { it.second.delete() }
            throw e
        } catch (e: Exception) {
            fetched.forEach { it.second.delete() }
            return@withContext false
        }
        val saved = fetched.all { (source, temp) -> temp.renameTo(File(dir, source.fileName)) }
        fetched.forEach { it.second.delete() }
        if (saved) prefs.edit().putLong(KEY_UPDATED, clock()).putInt(KEY_FORMAT, FORMAT).apply()
        saved
    }

    /** Fetches [source] with the sub-lists it includes, into one file beside where it will be kept. */
    private fun fetch(source: Source): File {
        val temp = File(dir, source.fileName + ".download")
        val parts = ArrayList<File>()
        try {
            download(source.url, temp)
            if (!looksLikeList(temp, source.minRules)) throw IOException("${source.fileName} is not an ad list")
            val names = temp.bufferedReader().useLines { lines -> lines.mapNotNull(::includeOf).distinct().toList() }
            if (names.isEmpty()) return temp
            if (names.size > MAX_INCLUDES) throw IOException("${source.fileName} includes too many lists")
            val base = source.url.toHttpUrlOrNull() ?: throw IOException("${source.url} is not an address")
            val fetched = names.associateWith { name ->
                // A name with no folder in it resolves beside the list, on its own server, as uBlock Origin resolves it.
                val url = base.resolve(name)?.takeIf { it.host == base.host } ?: throw IOException("$name is elsewhere")
                File(dir, "${source.fileName}.$name.download").also { part ->
                    parts += part
                    download(url.toString(), part)
                    if (!looksLikeList(part, minRules = 1)) throw IOException("$name is not an ad list")
                }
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

    private fun download(url: String, into: File) {
        val request = Request.Builder().url(url).header("Cache-Control", "no-cache").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} for $url")
            response.body?.byteStream()?.use { input -> into.outputStream().use { input.copyTo(it) } }
                ?: throw IOException("Empty response for $url")
        }
    }

    companion object {
        const val KEY_UPDATED = "adblock_lists_updated"
        const val KEY_TRIED = "adblock_lists_tried"
        const val KEY_FORMAT = "adblock_lists_format"

        /** How the copies on the phone were fetched: 2 once uBlock's lists come with their sub-lists. */
        const val FORMAT = 2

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
            return file.bufferedReader().useLines { lines -> lines.take(minRules + 1).count() > minRules }
        }

        private fun defaultClient() = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}

/** Sites by the public suffix list OkHttp carries: www.bbc.co.uk → bbc.co.uk. */
object PublicSuffixSites : DomainResolver {
    override fun siteOf(host: String): String =
        "https://$host/".toHttpUrlOrNull()?.topPrivateDomain() ?: host
}
