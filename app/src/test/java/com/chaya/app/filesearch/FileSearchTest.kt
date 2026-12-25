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
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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

        assertTrue(found.isLink)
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

    // ---- searching ---- //

    /** Sources that answer when told to, and, as Python does, go on after their search was left. */
    private class Sources : FileFinder {
        val asked = mutableListOf<Triple<FileSource, String, SearchKind?>>()
        private val answers = mutableMapOf<Pair<FileSource, String>, CompletableDeferred<List<FoundFile>>>()

        fun answer(source: FileSource, words: String) = answers.getOrPut(source to words) { CompletableDeferred() }
        fun forget(source: FileSource, words: String) = answers.remove(source to words)

        override suspend fun find(source: FileSource, words: String, kind: SearchKind?): List<FoundFile> {
            asked += Triple(source, words, kind)
            return withContext(NonCancellable) { answer(source, words).await() }
        }
    }

    private val sources = Sources()
    private fun TestScope.search() = FileSearch(backgroundScope, sources)

    @Test
    fun `each source's files show as they come, the closest names first`() = runTest {
        val search = search()
        search.search("  bunny ", SearchKind.VIDEO)
        runCurrent()
        assertEquals(FileSource.entries.map { Triple(it, "bunny", SearchKind.VIDEO) }, sources.asked)
        assertEquals(FileSource.entries, search.run.value!!.looking)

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
    fun `a file two sources list is shown once`() = runTest {
        val search = search()
        search.search("bunny", null)
        listOf(FileSource.ODCRAWLER, FileSource.EYEDEX).forEach {
            sources.answer(it, "bunny").complete(listOf(file("a", it, 90, url = "https://same.example/a")))
        }
        runCurrent()
        assertEquals(listOf(FileSource.ODCRAWLER), search.run.value!!.files.map { it.source })
    }

    @Test
    fun `an answer to a search already left is dropped`() = runTest {
        val search = search()
        search.search("old", null)
        runCurrent()
        search.search("new", null)
        runCurrent()

        sources.answer(FileSource.ODCRAWLER, "old").complete(listOf(file("old", FileSource.ODCRAWLER, 90)))
        runCurrent()

        val run = search.run.value!!
        assertEquals("new", run.words)
        assertEquals(emptyList<FoundFile>(), run.files)
        assertEquals(FileSource.entries, run.looking)
    }

    @Test
    fun `Try again asks only what failed and keeps the rest`() = runTest {
        val search = search()
        search.search("bunny", null)
        sources.answer(FileSource.ODCRAWLER, "bunny").completeExceptionally(FileSearchException(SearchProblem.NETWORK))
        sources.answer(FileSource.SITES, "bunny").completeExceptionally(IllegalStateException("a bug"))
        sources.answer(FileSource.ARCHIVE, "bunny").complete(listOf(file("a", FileSource.ARCHIVE, 90)))
        sources.answer(FileSource.EYEDEX, "bunny").complete(emptyList())
        runCurrent()
        assertEquals(
            mapOf(FileSource.ODCRAWLER to SearchProblem.NETWORK, FileSource.SITES to SearchProblem.UNAVAILABLE),
            search.run.value!!.failed,
        )

        sources.asked.clear()
        listOf(FileSource.ODCRAWLER, FileSource.SITES).forEach { sources.forget(it, "bunny") }
        search.tryAgain()
        runCurrent()

        assertEquals(listOf(FileSource.ODCRAWLER, FileSource.SITES), sources.asked.map { it.first })
        assertEquals(listOf("a"), search.run.value!!.files.map { it.name })
        assertEquals(listOf(FileSource.ODCRAWLER, FileSource.SITES), search.run.value!!.looking)
    }

    @Test
    fun `nothing is asked without words`() = runTest {
        val search = search()
        search.search("  ", null)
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
