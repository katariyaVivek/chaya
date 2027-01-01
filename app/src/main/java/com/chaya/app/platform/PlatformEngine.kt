package com.chaya.app.platform

import android.content.Context
import com.chaquo.python.Kwarg
import com.chaquo.python.PyException
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.chaya.app.filesearch.FileFinder
import com.chaya.app.filesearch.FileQuery
import com.chaya.app.filesearch.FileSearchException
import com.chaya.app.filesearch.FileSource
import com.chaya.app.filesearch.FoundFile
import com.chaya.app.filesearch.SearchProblem
import com.chaya.app.filesearch.SiteProblem
import com.chaya.app.filesearch.SiteReader
import com.chaya.app.filesearch.SiteState
import com.chaya.app.plugins.PluginBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Finds out what a link to YouTube, Instagram, TikTok, X or Pinterest holds, by running yt-dlp (a Python program)
 * inside the app. It only looks things up: the files themselves are fetched by chaya's own downloader.
 *
 * [sets] chooses between the copy of yt-dlp in the app and newer ones [EngineUpdater] fetched; the choice is
 * made once, when Python starts, before anything imports yt-dlp. Without it the app's copy is used.
 */
class PlatformEngine(context: Context, private val sets: EngineSets? = null) :
    LinkFinder, ProfileListing, PlaylistListing, FileFinder, SiteReader {
    private val appContext = context.applicationContext

    override suspend fun find(url: String, cookieFile: File?): PlatformMedia = extract(url, cookieFile)

    override suspend fun findOnPage(url: String, cookieFile: File?): PlatformMedia = extract(url, cookieFile, page = true)

    // One lookup at a time keeps memory and CPU bounded on a phone; Python would serialize them anyway.
    private val oneAtATime = Mutex()

    /**
     * Looks up [url]. [cookieFile] (Netscape format) lets yt-dlp see what the signed-in browser sees. With [page], an
     * ordinary page is read for what it has (`chaya_engine.page_media`).
     * @throws PlatformException with a message fit for the screen when the link can't be used.
     */
    suspend fun extract(url: String, cookieFile: File? = null, page: Boolean = false): PlatformMedia =
        oneAtATime.withLock {
            withContext(Dispatchers.IO) {
                PlatformMedia.parse(runEngine(url, cookieFile, page))
            }
        }

    // An account's listing can take minutes; it has its own turn so single links are not held up behind it.
    private val oneListing = Mutex()

    // Flat playlist/channel listings run signed out on their own turn so they do not block single-video lookups.
    private val onePlaylistListing = Mutex()

    /** Lists a YouTube playlist or channel flat (`chaya_engine.playlists.list_playlist`), signed out. */
    override suspend fun listPlaylist(url: String, out: File, stop: File): String =
        onePlaylistListing.withLock {
            withContext(Dispatchers.IO) {
                try {
                    python().getModule("chaya_engine.playlists").callAttr(
                        "list_playlist",
                        url,
                        cacheDir().absolutePath,
                        out.absolutePath,
                        stop.absolutePath,
                    ).toString().also { sets?.runFinished(engineFailed = false) }
                } catch (e: PyException) {
                    sets?.runFinished(engineFailed = true)
                    ENGINE_FAILED
                } catch (e: LinkageError) {
                    ENGINE_FAILED
                }
            }
        }

    /** Lists an account's posts for its ZIP archive (`chaya_engine.profiles`); returns the engine's JSON summary. */
    override suspend fun list(profile: ProfileMatch, cookieFile: File?, out: File, stop: File): String =
        oneListing.withLock {
            withContext(Dispatchers.IO) {
                try {
                    python().getModule("chaya_engine.profiles").callAttr(
                        "list_profile",
                        ProfileMatch.siteOf(profile.platform),
                        profile.username,
                        cacheDir().absolutePath,
                        cookieFile?.absolutePath,
                        out.absolutePath,
                        stop.absolutePath,
                    ).toString().also { sets?.runFinished(engineFailed = false) }
                } catch (e: PyException) {
                    sets?.runFinished(engineFailed = true)
                    ENGINE_FAILED
                } catch (e: LinkageError) {
                    ENGINE_FAILED
                }
            }
        }

    private val box = BoxForEngine(PluginBox(appContext))

    // A search left for another cannot be stopped in Python; its threads are bounded so a few of them do not pile up.
    private val searches = Dispatchers.IO.limitedParallelism(2 * FileSource.entries.size)

    /** Asks one source for files (`chaya_engine.search`). */
    override suspend fun find(source: FileSource, query: FileQuery): List<FoundFile> = ask(source.id, source, query)

    override suspend fun known(query: FileQuery): List<FoundFile> = ask("known", FileSource.MINE, query)

    private suspend fun ask(name: String, source: FileSource, query: FileQuery): List<FoundFile> =
        withContext(searches) {
            val answer = try {
                python().getModule("chaya_engine.search")
                    .callAttr(
                        "search", name, query.words, query.kind?.id, cacheDir().absolutePath, query.newest,
                        query.sites.joinToString("\n"), box,
                    )
                    .toString()
            } catch (e: PyException) {
                throw FileSearchException(SearchProblem.UNAVAILABLE, e)
            } catch (e: LinkageError) {
                throw FileSearchException(SearchProblem.UNAVAILABLE, e)
            }
            FoundFile.parse(source, answer)
        }

    /** Reads the person's own sites, forgetting any other (`chaya_engine.own_sites`). */
    override suspend fun read(addresses: List<String>): Map<String, SiteState> = withContext(searches) {
        try {
            val answer = python().getModule("chaya_engine.own_sites")
                .callAttr("status", addresses.joinToString("\n"), cacheDir().absolutePath)
            val states = SiteState.parse(answer.toString())
            if (SiteState.Plugin !in states.values || box.isPossible()) {
                states
            } else {
                states.mapValues { (_, state) -> if (state == SiteState.Plugin) SiteState.Unread(SiteProblem.NO_BOX) else state }
            }
        } catch (_: PyException) {
            emptyMap()
        } catch (_: LinkageError) {
            emptyMap()
        }
    }

    private fun cacheDir() = File(appContext.cacheDir, "yt-dlp").apply { mkdirs() }

    private fun runEngine(url: String, cookieFile: File?, page: Boolean): String {
        val cacheDir = cacheDir()
        return try {
            python().getModule("chaya_engine.extract")
                // The site's subtitles too, saved with the video; its chapters come with every answer
                .callAttr(
                    "extract", url, cacheDir.absolutePath, cookieFile?.absolutePath, Kwarg("subtitles", true), Kwarg("page", page),
                )
                .toString()
                .also { sets?.runFinished(engineFailed = false) }
        } catch (e: PyException) {
            // extract() turns every failure of a lookup into an answer; an error that escapes it means the
            // engine itself is broken.
            sets?.runFinished(engineFailed = true)
            throw PlatformException(PlatformException.Kind.ENGINE, e.message)
        } catch (e: LinkageError) {
            // The Python runtime's native part is missing for this phone's processor.
            throw PlatformException(PlatformException.Kind.ENGINE, e.message)
        }
    }

    /** Compiles a wheel fetched by [EngineUpdater] for this phone's Python (`chaya_engine.paths.compile_wheel`). */
    fun compileWheel(wheel: File, out: File, expectedModule: String) {
        python().getModule("chaya_engine.paths").callAttr("compile_wheel", wheel.absolutePath, out.absolutePath, expectedModule)
    }

    /** The version of a library inside the app, as Python reports it; null when the app has none. */
    fun installedVersion(name: String): String? =
        python().getModule("chaya_engine.paths").callAttr("installed_version", name)?.toString()

    private fun python(): Python {
        synchronized(startLock) {
            if (!Python.isStarted()) Python.start(AndroidPlatform(appContext))
            val chooser = sets
            if (!engineChosen && chooser != null) {
                engineChosen = true
                val runtime = ChaquopyRuntime(Python.getInstance())
                // Whatever goes wrong in choosing (a full disk, say), the app's own copy still works.
                runCatching { chooser.activate(runtime) }.onFailure { runCatching { runtime.drop() } }
            }
        }
        return Python.getInstance()
    }

    /** [EngineRuntime] through Chaquopy: `chaya_engine.paths` and `chaya_engine.selftest`. */
    class ChaquopyRuntime(private val python: Python) : EngineRuntime {
        override fun use(files: List<File>) {
            python.getModule("chaya_engine.paths").callAttr("use", files.map { it.absolutePath }.toTypedArray())
        }

        override fun drop() {
            python.getModule("chaya_engine.paths").callAttr("drop")
        }

        override fun status(): String = python.getModule("chaya_engine.selftest").callAttr("status").toString()
    }

    private companion object {
        val startLock = Any()

        /** Whether the copy of the engine has been chosen in this process; once, before the first import. */
        var engineChosen = false
        const val ENGINE_FAILED = """{"error": {"kind": "unknown"}}"""
    }
}

/** [PluginBox] as `chaya_engine.plugins` calls it, by name: `pages` is a `plugins.Pages`. */
class BoxForEngine(private val box: PluginBox) {
    fun isPossible(): Boolean = box.isPossible()

    fun run(name: String, source: String, query: String, pages: PyObject): String =
        box.run(name, source, query) { asked -> pages.callAttr("answer", asked).toJava(ByteArray::class.java) }
}
