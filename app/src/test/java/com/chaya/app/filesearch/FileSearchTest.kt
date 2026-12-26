package com.chaya.app.filesearch

import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale

/** The file search: what the engine answers, read; and each source's answer kept with the search it was for. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FileSearchTest {

    private fun file(name: String, source: FileSource, score: Int, url: String = "https://${source.id}.example/$name") =
        FoundFile(name = name, url = url, source = source, kind = null, score = score)

    // ---- the engine's answer ---- //

    @Test
    fun `a file is read with its size, its folder and what it is`() {
        val found = FoundFile.parse(
            FileSource.ODCRAWLER,
            """{"results": [{"name": "Big.Buck.Bunny.mkv", "url": "http://example.org/v/Big.Buck.Bunny.mkv", "source": "odcrawler",
                "score": 92, "link": false, "kind": "video", "host": "example.org", "mime": "video/x-matroska",
                "size": 892862006, "duration": null, "title": null, "thumbnail": null, "folder": "http://example.org/v/"}]}""",
        ).single()

        assertEquals(SearchKind.VIDEO, found.kind)
        assertEquals("851.5 MB · example.org · ODCrawler", found.detail)
        val download = found.toDownload()
        assertEquals("Big.Buck.Bunny.mkv", download.fileName)
        assertEquals("Big.Buck.Bunny", download.title)
        assertEquals("http://example.org/v/", download.pageUrl)
        assertEquals("video/x-matroska", download.mimeType)
        assertEquals(892862006L, download.expectedBytes)
    }

    @Test
    fun `a video is a link, with its length and channel`() {
        val found = FoundFile.parse(
            FileSource.SITES,
            """{"results": [{"name": "Big Buck Bunny", "url": "https://www.youtube.com/watch?v=1", "score": 91, "link": true,
                "kind": "video", "host": "youtube.com", "mime": null, "size": null, "duration": 634.0, "title": "Blender"}]}""",
        ).single()

        assertEquals(FoundAs.VIDEO_PAGE, found.foundAs)
        assertNull(found.sizeBytes)
        assertEquals("10:34 · Blender · YouTube", found.detail)
    }

    @Test
    fun `only web addresses are taken, and an unknown kind is no kind`() {
        val found = FoundFile.parse(
            FileSource.EYEDEX,
            """{"results": [{"name": "a", "url": "file:///data/a"}, {"name": "b", "url": "javascript:1"},
                {"name": "c.nfo", "url": "https://x.example/c.nfo", "kind": "other"}]}""",
        )
        assertEquals(listOf("c.nfo"), found.map { it.name })
        assertNull(found.single().kind)
    }

    @Test
    fun `an error, or an answer that cannot be read, is a problem to say`() {
        fun problem(json: String) =
            assertThrows(FileSearchException::class.java) { FoundFile.parse(FileSource.ARCHIVE, json) }.problem
        assertEquals(SearchProblem.NETWORK, problem("""{"error": {"kind": "network", "detail": "x"}}"""))
        assertEquals(SearchProblem.RATE_LIMITED, problem("""{"error": {"kind": "rate_limited"}}"""))
        assertEquals(SearchProblem.UNAVAILABLE, problem("""{"error": {"kind": "something new"}}"""))
        assertEquals(SearchProblem.UNAVAILABLE, problem("not json"))
        assertEquals(SearchProblem.UNAVAILABLE, problem("{}"))
    }

    @Test
    fun `a page and a torrent are told from a file, and only a safe picture is taken`() {
        val page = FoundFile.parse(
            FileSource.MINE,
            """{"results": [{"name": "A story", "url": "https://x.example/a", "link": true, "page": true, "host": "x.example",
                "date": 1798192800, "thumbnail": "https://x.example/p.jpg"},
                {"name": "B", "url": "https://x.example/b", "link": true, "page": true, "thumbnail": "http://x.example/p.jpg"}]}""",
        )
        assertEquals(listOf(FoundAs.PAGE, FoundAs.PAGE), page.map { it.foundAs })
        assertEquals(listOf("https://x.example/p.jpg", null), page.map { it.thumbnailUrl })
        assertTrue(page[0].detail, page[0].detail.endsWith("2026 · x.example · Your sites") || "Dec · x.example" in page[0].detail)

        val torrents = FoundFile.parse(
            FileSource.TORRENTS,
            """{"results": [{"name": "Ubuntu", "url": "magnet:?xt=urn:btih:aa", "link": true, "size": 2048, "seeds": 1},
                {"name": "Papers", "url": "magnet:?xt=urn:btih:bb", "link": true, "seeds": null},
                {"name": "C", "url": "https://x.example/c.torrent", "link": true}]}""",
        )
        assertEquals(listOf(FoundAs.TORRENT, FoundAs.TORRENT), torrents.map { it.foundAs })
        assertEquals(listOf("2.0 KB · 1 seed · Torrents", "Torrents"), torrents.map { it.detail })
        val elsewhere = """{"results": [{"name": "a", "url": "magnet:?xt=urn:btih:aa"}]}"""
        assertEquals(emptyList<FoundFile>(), FoundFile.parse(FileSource.EYEDEX, elsewhere))
        assertEquals("a search plugin's", FoundAs.TORRENT, FoundFile.parse(FileSource.MINE, elsewhere).single().foundAs)
    }

    @Test
    fun `a date is a day while it is recent, then a month`() {
        val now = Instant.parse("2026-12-25T10:00:00Z")
        fun label(day: String) = dateLabel(Instant.parse("${day}T10:00:00Z").epochSecond, now, ZoneOffset.UTC, Locale.UK)
        assertEquals("24 Dec", label("2026-12-24"))
        assertEquals("3 Mar", label("2026-03-03"))
        assertEquals("Jan 2026", label("2026-01-03"))
        assertEquals("Dec 2020", label("2020-12-25"))
    }

    // ---- searching ---- //

    /** Sources that answer when told to, and, as Python does, go on after their search was left. */
    private class Sources : FileFinder {
        val asked = mutableListOf<Pair<FileSource, FileQuery>>()
        private val answers = mutableMapOf<Pair<FileSource, String>, CompletableDeferred<List<FoundFile>>>()

        fun answer(source: FileSource, words: String) = answers.getOrPut(source to words) { CompletableDeferred() }
        fun forget(source: FileSource, words: String) = answers.remove(source to words)

        override suspend fun find(source: FileSource, query: FileQuery): List<FoundFile> {
            asked += source to query
            return withContext(NonCancellable) { answer(source, query.words).await() }
        }

        val remembered = mutableMapOf<String, CompletableDeferred<List<FoundFile>>>()

        override suspend fun known(query: FileQuery): List<FoundFile> =
            withContext(NonCancellable) { remembered[query.words]?.await().orEmpty() }
    }

    private val sources = Sources()
    private var time = 1_000L
    private val memory = SearchMemory()
    private fun TestScope.search() = FileSearch(backgroundScope, sources, memory) { time }
    private val everywhere = FileQuery("bunny").sources

    /** What every source but [but] finds: nothing. */
    private fun nothingFound(words: String, vararg but: FileSource) =
        (FileSource.entries - but.toSet()).forEach { sources.answer(it, words).complete(emptyList()) }

    @Test
    fun `each source's files show as they come, the closest names first`() = runTest {
        val search = search()
        nothingFound("bunny", FileSource.ODCRAWLER, FileSource.ARCHIVE, FileSource.EYEDEX, FileSource.SITES)
        search.search(FileQuery("  bunny ", SearchKind.VIDEO))
        assertEquals(FileQuery("bunny", SearchKind.VIDEO).sources, search.run.value!!.looking)
        runCurrent()
        assertEquals(setOf(FileQuery("bunny", SearchKind.VIDEO)), sources.asked.map { it.second }.toSet())

        sources.answer(FileSource.ARCHIVE, "bunny").complete(listOf(file("b", FileSource.ARCHIVE, 90), file("c", FileSource.ARCHIVE, 70)))
        runCurrent()
        assertEquals(listOf("b", "c"), search.run.value!!.files.map { it.name })

        sources.answer(FileSource.ODCRAWLER, "bunny").complete(listOf(file("a", FileSource.ODCRAWLER, 90), file("d", FileSource.ODCRAWLER, 80)))
        runCurrent()
        // ODCrawler comes first of two as close
        assertEquals(listOf("a", "b", "d", "c"), search.run.value!!.files.map { it.name })
        assertEquals(listOf(FileSource.EYEDEX, FileSource.SITES), search.run.value!!.looking)
    }

    @Test
    fun `what is remembered of the person's sites shows at once, until they have answered`() = runTest {
        val search = search()
        val query = FileQuery("bunny", onlyMine = true, sites = listOf("https://a.example/"))
        sources.remembered["bunny"] = CompletableDeferred(listOf(file("a", FileSource.MINE, 90), file("gone", FileSource.MINE, 80)))
        search.search(query)
        runCurrent()
        assertEquals(listOf("a", "gone"), search.run.value!!.files.map { it.name })
        assertEquals("still looking", listOf(FileSource.MINE), search.run.value!!.looking)

        sources.answer(FileSource.MINE, "bunny").complete(listOf(file("a", FileSource.MINE, 90), file("new", FileSource.MINE, 70)))
        runCurrent()
        assertEquals(listOf("a", "new"), search.run.value!!.files.map { it.name })
        assertNull(search.run.value!!.lookingWords)
    }

    @Test
    fun `what is remembered is dropped when it comes after the full answer or for a search left`() = runTest {
        val search = search()
        val sites = listOf("https://a.example/")
        val late = listOf("bunny", "moon").associateWith { CompletableDeferred<List<FoundFile>>() }
        sources.remembered += late
        sources.answer(FileSource.MINE, "bunny").complete(emptyList())
        search.search(FileQuery("bunny", onlyMine = true, sites = sites))
        runCurrent()
        late.getValue("bunny").complete(listOf(file("late", FileSource.MINE, 90)))
        runCurrent()
        assertEquals(mapOf(FileSource.MINE to SourceAnswer.Found(emptyList())), search.run.value!!.answers)

        search.search(FileQuery("moon", onlyMine = true, sites = sites))
        runCurrent()
        search.search(FileQuery("sun", onlyMine = true, sites = sites))
        runCurrent()
        late.getValue("moon").complete(listOf(file("late", FileSource.MINE, 90)))
        runCurrent()
        assertEquals(mapOf(FileSource.MINE to SourceAnswer.Looking), search.run.value!!.answers)
    }

    @Test
    fun `memory that cannot be read leaves the sites to answer, and Try again shows what is remembered too`() = runTest {
        val search = search()
        val query = FileQuery("bunny", onlyMine = true, sites = listOf("https://a.example/"))
        sources.remembered["bunny"] = CompletableDeferred<List<FoundFile>>().apply { completeExceptionally(FileSearchException(SearchProblem.UNAVAILABLE)) }
        search.search(query)
        runCurrent()
        assertEquals(mapOf(FileSource.MINE to SourceAnswer.Looking), search.run.value!!.answers)
        sources.answer(FileSource.MINE, "bunny").completeExceptionally(FileSearchException(SearchProblem.NETWORK))
        runCurrent()
        assertEquals(setOf(FileSource.MINE), search.run.value!!.failed.keys)

        sources.forget(FileSource.MINE, "bunny")
        sources.remembered["bunny"] = CompletableDeferred(listOf(file("a", FileSource.MINE, 90)))
        search.tryAgain(query.sites)
        runCurrent()
        assertEquals(mapOf(FileSource.MINE to SourceAnswer.Known(listOf(file("a", FileSource.MINE, 90)))), search.run.value!!.answers)
    }

    @Test
    fun `a file two sources list is shown once`() = runTest {
        val search = search()
        search.search(FileQuery("bunny"))
        listOf(FileSource.ODCRAWLER, FileSource.EYEDEX).forEach {
            sources.answer(it, "bunny").complete(listOf(file("a", it, 90, url = "https://same.example/a")))
        }
        runCurrent()
        assertEquals(listOf(FileSource.ODCRAWLER), search.run.value!!.files.map { it.source })
    }

    @Test
    fun `an answer to a search already left is dropped`() = runTest {
        val search = search()
        search.search(FileQuery("old"))
        runCurrent()
        search.search(FileQuery("new"))
        runCurrent()

        sources.answer(FileSource.ODCRAWLER, "old").complete(listOf(file("old", FileSource.ODCRAWLER, 90)))
        runCurrent()

        val run = search.run.value!!
        assertEquals("new", run.query.words)
        assertEquals(emptyList<FoundFile>(), run.files)
        assertEquals(everywhere, run.looking)
    }

    @Test
    fun `Try again asks only what failed and keeps the rest`() = runTest {
        val search = search()
        search.search(FileQuery("bunny"))
        sources.answer(FileSource.ODCRAWLER, "bunny").completeExceptionally(FileSearchException(SearchProblem.NETWORK))
        sources.answer(FileSource.SITES, "bunny").completeExceptionally(IllegalStateException("a bug"))
        sources.answer(FileSource.ARCHIVE, "bunny").complete(listOf(file("a", FileSource.ARCHIVE, 90)))
        nothingFound("bunny", FileSource.ODCRAWLER, FileSource.SITES, FileSource.ARCHIVE)
        runCurrent()
        assertEquals(
            mapOf(FileSource.ODCRAWLER to SearchProblem.NETWORK, FileSource.SITES to SearchProblem.UNAVAILABLE),
            search.run.value!!.failed,
        )

        sources.asked.clear()
        listOf(FileSource.ODCRAWLER, FileSource.SITES).forEach { sources.forget(it, "bunny") }
        search.tryAgain(emptyList())
        runCurrent()

        assertEquals(listOf(FileSource.ODCRAWLER, FileSource.SITES), sources.asked.map { it.first })
        assertEquals(listOf("a"), search.run.value!!.files.map { it.name })
        assertEquals(listOf(FileSource.ODCRAWLER, FileSource.SITES), search.run.value!!.looking)
    }

    @Test
    fun `only the sources that hold a kind are asked, and the person's sites when there are any`() {
        assertEquals(FileSource.entries - FileSource.MINE, FileQuery("a").sources)
        assertEquals(FileSource.entries, FileQuery("a", sites = listOf("https://a.example/")).sources)
        assertEquals(listOf(FileSource.MINE), FileQuery("a", onlyMine = true, sites = listOf("https://a.example/")).sources)
        assertTrue(FileSource.ARXIV in FileQuery("a", SearchKind.DOCUMENT).sources)
        assertTrue(FileSource.ARXIV !in FileQuery("a", SearchKind.VIDEO).sources && FileSource.SITES !in FileQuery("a", SearchKind.PICTURE).sources)
    }

    @Test
    fun `the newest come first, and those of no known date last`() {
        val files = listOf("undated" to null, "old" to 100L, "new" to 900L).map { (name, date) ->
            file(name, FileSource.ARCHIVE, 90).copy(dateSeconds = date)
        } + file("close", FileSource.ARCHIVE, 99).copy(dateSeconds = 100)
        val answers = mapOf(FileSource.ARCHIVE to SourceAnswer.Found(files))
        assertEquals(listOf("new", "close", "old", "undated"), FileSearchRun(1, FileQuery("a", newest = true), answers).files.map { it.name })
        assertEquals("close", FileSearchRun(1, FileQuery("a"), answers).files.first().name)
    }

    @Test
    fun `a torrent two sources list is shown once, as the one more people share`() {
        fun torrent(source: FileSource, query: String, seeds: Int?) =
            file("moon", source, 90).copy(url = "magnet:?$query", foundAs = FoundAs.TORRENT, seeds = seeds)
        val answers = mapOf(
            FileSource.MINE to SourceAnswer.Found(listOf(torrent(FileSource.MINE, "dn=x&xt=urn:btih:AB12", 3), torrent(FileSource.MINE, "xt=urn:btih:cd", 1))),
            FileSource.TORRENTS to SourceAnswer.Found(listOf(torrent(FileSource.TORRENTS, "xt=urn:btih:ab12&dn=moon", 9), torrent(FileSource.TORRENTS, "xt=urn:btih:cd&dn=y", null))),
        )
        assertEquals(listOf(FileSource.TORRENTS to 9, FileSource.MINE to 1), FileSearchRun(1, FileQuery("moon"), answers).files.map { it.source to it.seeds })
    }

    @Test
    fun `the same search within five minutes asks nobody again but the person's own sites`() = runTest {
        val search = search()
        val query = FileQuery("bunny", sites = listOf("https://a.example/"))
        nothingFound("bunny", FileSource.ARCHIVE, FileSource.EYEDEX)
        sources.answer(FileSource.ARCHIVE, "bunny").complete(listOf(file("a", FileSource.ARCHIVE, 90)))
        sources.answer(FileSource.EYEDEX, "bunny").completeExceptionally(FileSearchException(SearchProblem.NETWORK))
        search.search(query)
        runCurrent()

        sources.asked.clear()
        search.search(query)
        assertEquals(listOf("a"), search.run.value!!.files.map { it.name })
        runCurrent()
        assertEquals("what failed is asked again", listOf(FileSource.MINE, FileSource.EYEDEX), sources.asked.map { it.first })

        sources.asked.clear()
        search.search(query.copy(newest = true))
        runCurrent()
        assertEquals("another question", query.sources, sources.asked.map { it.first })

        time += 5 * 60_000
        sources.asked.clear()
        search.search(query)
        runCurrent()
        assertEquals("too long ago", query.sources, sources.asked.map { it.first })
    }

    @Test
    fun `a search made on another screen leaves this one's results, and a new screen goes on from the last`() = runTest {
        nothingFound("bunny", FileSource.ARCHIVE)
        sources.answer(FileSource.ARCHIVE, "bunny").complete(listOf(file("a", FileSource.ARCHIVE, 90)))
        val first = search()
        first.search(FileQuery("bunny"))
        runCurrent()
        val second = search()
        second.search(FileQuery("moon", newest = true))
        runCurrent()

        assertEquals("bunny" to listOf("a"), first.run.value!!.let { run -> run.query.words to run.files.map { it.name } })
        assertEquals(FileQuery("moon", newest = true), search().lastAnywhere)
    }

    @Test
    fun `Try again asks the person's sites as they are now, and not at all once there are none`() = runTest {
        val asked = mutableListOf<List<String>>()
        val finder = FileFinder { source, query ->
            if (source == FileSource.MINE) asked += query.sites
            throw FileSearchException(SearchProblem.NETWORK)
        }
        val search = FileSearch(backgroundScope, finder, SearchMemory()) { 1_000L }
        search.search(FileQuery("bunny", sites = listOf("https://a.example/", "https://b.example/")))
        runCurrent()
        search.tryAgain(listOf("https://b.example/"))
        runCurrent()
        search.tryAgain(emptyList())
        runCurrent()
        assertEquals(listOf(listOf("https://a.example/", "https://b.example/"), listOf("https://b.example/")), asked)
        assertFalse(FileSource.MINE in search.run.value!!.answers)
    }

    @Test
    fun `sources are named while they are few, and counted when they are many`() {
        fun run(vararg answers: Pair<FileSource, SourceAnswer>) = FileSearchRun(1, FileQuery("a"), mapOf(*answers))
        val away = SourceAnswer.Failed(SearchProblem.NETWORK)
        assertNull(run(FileSource.NASA to SourceAnswer.Found(emptyList())).lookingWords)
        assertEquals("Looking in NASA…", run(FileSource.NASA to SourceAnswer.Looking).lookingWords)
        assertEquals("Looking in 11 places…", run(*everywhere.map { it to SourceAnswer.Looking }.toTypedArray()).lookingWords)
        assertEquals(
            listOf("Eyedex and NASA could not be reached.", "arXiv is busy, try again in a few minutes."),
            run(FileSource.EYEDEX to away, FileSource.NASA to away, FileSource.ARXIV to SourceAnswer.Failed(SearchProblem.RATE_LIMITED)).failedWords,
        )
    }

    @Test
    fun `nothing is asked without words`() = runTest {
        val search = search()
        search.search(FileQuery("  "))
        runCurrent()
        assertNull(search.run.value)
        assertTrue(sources.asked.isEmpty())
    }

    @Test
    fun `a failed or stopped download is offered again, any other is not`() {
        val tasks = DownloadState.entries.mapIndexed { i, state ->
            DownloadTask(id = i.toLong(), url = state.name, pageUrl = null, fileName = "a", mimeType = null, state = state)
        }
        assertEquals(DownloadState.entries.map { it.name }.toSet() - setOf("FAILED", "CANCELLED"), savedAddresses(tasks))
    }
}
