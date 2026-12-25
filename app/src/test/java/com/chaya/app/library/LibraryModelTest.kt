package com.chaya.app.library

import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the library shows: finished things only, a post's files on one tile, kinds, sites and search. */
class LibraryModelTest {

    private fun task(
        id: Long,
        title: String,
        fileName: String = "$title.mp4",
        mimeType: String? = "video/mp4",
        page: String = "https://www.youtube.com/watch?v=$id",
        state: DownloadState = DownloadState.COMPLETED,
        finishedAt: Long = id * 1000,
        groupKey: String? = null,
        url: String = "https://cdn.example/$id",
    ) = DownloadTask(
        id = id, url = url, pageUrl = page, fileName = fileName, mimeType = mimeType, state = state,
        updatedAt = finishedAt, title = title, groupKey = groupKey,
    )

    private val post = "https://www.instagram.com/p/abc/\nSunset"
    private val tasks = listOf(
        task(1, "Me at the zoo"),
        task(2, "Sunset (1 of 3)", "Sunset (1 of 3).jpg", "image/jpeg", "https://www.instagram.com/p/abc/", groupKey = post),
        task(3, "Sunset (2 of 3)", "Sunset (2 of 3).jpg", "image/jpeg", "https://www.instagram.com/p/abc/", groupKey = post),
        task(4, "Sunset (3 of 3)", "Sunset (3 of 3).mp4", "video/mp4", "https://www.instagram.com/p/abc/", groupKey = post),
        task(5, "A song", "A song.m4a", "audio/mp4", "https://www.tiktok.com/@a/video/5"),
        task(6, "Still going", state = DownloadState.DOWNLOADING),
        task(7, "Everything @someone posted", "someone.zip", "application/zip", "https://x.com/someone",
            url = "chaya-archive://x/someone"),
        task(8, "Cat", "Cat.webp", "image/webp", "https://x.com/someone/status/8"),
    )

    @Test
    fun `finished downloads only, newest first, a post's files on one tile in the order they were saved`() {
        val items = libraryItems(tasks)

        assertEquals(listOf("task:8", "task:7", "task:5", "post:$post", "task:1"), items.map { it.key })
        val tile = items.single { it is LibraryItem.Post }
        assertEquals(listOf(2L, 3L, 4L), tile.tasks.map { it.id })
        assertEquals("Sunset", tile.title)
        assertEquals(4000L, tile.finishedAt)
    }

    @Test
    fun `a post with one file left after filtering is an ordinary tile`() {
        val items = libraryItems(tasks, LibraryFilter(kind = FileKind.VIDEO))

        assertEquals(listOf("task:4", "task:1"), items.map { it.key })
    }

    @Test
    fun `kinds come from the type, then the name`() {
        assertEquals(FileKind.PICTURE, kindOf("image/jpeg", "x.bin"))
        assertEquals(FileKind.AUDIO, kindOf(null, "song.opus"))
        assertEquals(FileKind.VIDEO, kindOf("application/octet-stream", "clip.webm"))
        assertEquals(FileKind.ZIP, kindOf(null, "all.zip"))
        assertNull(kindOf("application/pdf", "doc.pdf"))
        assertEquals(FileKind.ZIP, kindOf(tasks[6]))
        // A stream is a video whatever its name.
        assertEquals(FileKind.VIDEO, kindOf(task(9, "Live", "Live", null, url = "https://cdn.example/master.m3u8")))
    }

    @Test
    fun `sites come from the page the download was found on`() {
        assertEquals(listOf(SourceSite.YOUTUBE, SourceSite.INSTAGRAM, SourceSite.TIKTOK, SourceSite.X, SourceSite.OTHER),
            listOf(tasks[0], tasks[1], tasks[4], tasks[7], task(10, "Elsewhere", page = "https://news.example/a")).map(::siteOf))
        assertEquals(SourceSite.YOUTUBE, siteOf(task(11, "Short", page = "https://m.youtube.com/shorts/x")))
        assertEquals(SourceSite.X, siteOf(task(12, "Old", page = "https://twitter.com/a/status/1")))
        assertEquals(SourceSite.OTHER, siteOf(task(13, "Lookalike", page = "https://notyoutube.com/x")))
        assertEquals(SourceSite.PINTEREST, siteOf(task(14, "Pin", page = "https://www.pinterest.co.uk/pin/1/")))
        assertEquals(SourceSite.PINTEREST, siteOf(task(15, "Pin", page = "https://pin.it/abc")))
        assertEquals(SourceSite.OTHER, siteOf(task(16, "Lookalike", page = "https://notpinterest.com/pin/1/")))
    }

    @Test
    fun `kind, site and search narrow the library together`() {
        assertEquals(listOf("task:8", "post:$post"),
            libraryItems(tasks, LibraryFilter(kind = FileKind.PICTURE)).map { it.key })
        assertEquals(listOf("task:8", "task:7"), libraryItems(tasks, LibraryFilter(site = SourceSite.X)).map { it.key })
        assertEquals(listOf("task:8"),
            libraryItems(tasks, LibraryFilter(kind = FileKind.PICTURE, site = SourceSite.X)).map { it.key })
        assertEquals(listOf("task:1"), libraryItems(tasks, LibraryFilter(query = "  ZOO ")).map { it.key })
        assertTrue(libraryItems(tasks, LibraryFilter(query = "nothing like this")).isEmpty())
        // The nearest, of the kind asked for, when nothing holds the words as typed
        val near = LibraryFilter(kind = FileKind.VIDEO, query = "sunste").keep(tasks)
        assertEquals(listOf(4L) to true, near.items.map { it.id } to near.closest)
        assertTrue(LibraryFilter(kind = FileKind.AUDIO, query = "sunste").keep(tasks).items.isEmpty())
        assertTrue(LibraryFilter().isEmpty)
    }

    @Test
    fun `the Library offers to narrow only by what tells its downloads apart`() {
        val video = task(1, "Me at the zoo")

        assertTrue("One kind from one site", narrowChoices(listOf(video, task(2, "Another")), null, null).isEmpty)
        assertEquals(
            NarrowChoices(listOf(FileKind.VIDEO, FileKind.AUDIO), emptyList()),
            narrowChoices(listOf(video, task(3, "Its sound", "Its sound.m4a", "audio/mp4")), null, null),
        )
        assertEquals(
            NarrowChoices(emptyList(), listOf(SourceSite.YOUTUBE, SourceSite.TIKTOK)),
            narrowChoices(listOf(video, task(4, "A dance", page = "https://www.tiktok.com/@a/video/4")), null, null),
        )
    }

    @Test
    fun `a choice stays offered after the last download it matched is deleted, so it can be let go`() {
        val left = listOf(task(1, "Me at the zoo"))

        assertTrue(FileKind.AUDIO in narrowChoices(left, FileKind.AUDIO, null).kinds)
        assertTrue(SourceSite.X in narrowChoices(left, null, SourceSite.X).sites)
    }

    @Test
    fun `a post is named without its place, and unfinished work is counted for the grid`() {
        assertEquals("Sunset", postTitle(tasks[1]))
        assertEquals("Me at the zoo", postTitle(tasks[0]))
        assertEquals(1, unfinishedCount(tasks))
    }

    @Test
    fun `a card says where it came from, then its size, or for a post how many files it holds`() {
        val items = libraryItems(tasks).associateBy { it.key }

        assertEquals("Instagram · 3 files", cardDetails(items.getValue("post:$post")))
        assertEquals("YouTube · 48.0 MB", cardDetails(LibraryItem.Single(task(1, "Me at the zoo").copy(totalBytes = 50_331_648L))))
        // Nothing known of its size: where it came from alone
        assertEquals("X", cardDetails(items.getValue("task:8")))
    }

    @Test
    fun `a card from a site the filter doesn't name says that site, not Other`() {
        // The CI walkthrough's grid: "Launch Event 2026" from a local page read "Other · 847.3 KB"
        val local = task(9, "Launch Event 2026", page = "http://10.0.2.2:8080/launch.html").copy(totalBytes = 867_635L)
        assertEquals("10.0.2.2 · 847.3 KB", cardDetails(LibraryItem.Single(local)))
        val news = task(10, "Morning news", page = "https://www.example-news.com/video/1").copy(totalBytes = 1_048_576L)
        assertEquals("example-news.com · 1.0 MB", cardDetails(LibraryItem.Single(news)))
        // Nothing to say where it came from: its size alone
        val unknown = task(11, "Clip", page = "", url = "content://somewhere/11").copy(totalBytes = 1_048_576L)
        assertEquals("1.0 MB", cardDetails(LibraryItem.Single(unknown)))
    }

    @Test
    fun `videos and streams play in Chaya, pictures, sound and ZIPs open as before`() {
        val file = "/data/files/downloads/x"
        assertTrue(playsInChaya(task(1, "Me at the zoo").copy(filePath = file)))
        assertTrue(playsInChaya(task(1, "Me at the zoo").copy(exportedUri = "content://media/external/video/1")))
        // A stream only Media3's cache holds: nothing else can read it
        assertTrue(playsInChaya(task(9, "Live", "Live", "application/x-mpegURL", url = "https://cdn.example/9.m3u8")))
        assertTrue(!playsInChaya(task(8, "Cat", "Cat.webp", "image/webp").copy(filePath = file)))
        assertTrue(!playsInChaya(task(5, "A song", "A song.m4a", "audio/mp4").copy(filePath = file)))
        assertTrue(!playsInChaya(task(7, "All", "someone.zip", "application/zip", url = "chaya-archive://x/someone").copy(filePath = file)))
    }

    @Test
    fun `openTargetOf maps tasks and library items to Player, Pictures, Zip, or External`() {
        val file = "/data/files/downloads/x"
        val video = task(1, "Me at the zoo").copy(filePath = file)
        val stream = task(9, "Live", "Live", "application/x-mpegURL", url = "https://cdn.example/9.m3u8")
        val postPic = task(2, "Sunset (1 of 3)", "Sunset (1 of 3).jpg", "image/jpeg", "https://www.instagram.com/p/abc/", groupKey = post).copy(filePath = file)
        val postVideo = task(4, "Sunset (3 of 3)", "Sunset (3 of 3).mp4", "video/mp4", "https://www.instagram.com/p/abc/", groupKey = post).copy(filePath = file)
        val singlePic = task(8, "Cat", "Cat.webp", "image/webp").copy(filePath = file)
        val zip = task(7, "All", "someone.zip", "application/zip", url = "chaya-archive://x/someone").copy(filePath = file)
        val zipNoFile = zip.copy(filePath = null, exportedUri = "content://downloads/7")
        val audio = task(5, "A song", "A song.m4a", "audio/mp4").copy(filePath = file)
        val doc = task(10, "Notes", "notes.pdf", "application/pdf").copy(filePath = file)

        assertEquals(SavedOpenTarget.Player(1L), openTargetOf(video))
        assertEquals(SavedOpenTarget.Player(9L), openTargetOf(stream))
        assertEquals(SavedOpenTarget.Pictures(2L, post = true), openTargetOf(postPic))
        assertEquals(SavedOpenTarget.Player(4L), openTargetOf(postVideo))
        assertEquals(SavedOpenTarget.Pictures(8L, post = false), openTargetOf(singlePic))
        assertEquals(SavedOpenTarget.Zip(7L), openTargetOf(zip))
        assertEquals(SavedOpenTarget.External(zipNoFile), openTargetOf(zipNoFile))
        assertEquals(SavedOpenTarget.External(audio), openTargetOf(audio))
        assertEquals(SavedOpenTarget.External(doc), openTargetOf(doc))

        assertTrue(opensInChaya(video))
        assertTrue(opensInChaya(stream))
        assertTrue(opensInChaya(postPic))
        assertTrue(opensInChaya(singlePic))
        assertTrue(opensInChaya(zip))
        assertTrue(!opensInChaya(zipNoFile))
        assertTrue(!opensInChaya(audio))
        assertTrue(!opensInChaya(doc))

        val postItem = LibraryItem.Post(post, listOf(postPic, postVideo))
        assertEquals(SavedOpenTarget.Pictures(2L, post = true), openTargetOf(postItem))
        assertEquals(SavedOpenTarget.Pictures(8L, post = false), openTargetOf(LibraryItem.Single(singlePic)))
        assertEquals(SavedOpenTarget.Zip(7L), openTargetOf(LibraryItem.Single(zip)))
        assertEquals(SavedOpenTarget.Player(1L), openTargetOf(LibraryItem.Single(video)))
        assertEquals(SavedOpenTarget.External(audio), openTargetOf(LibraryItem.Single(audio)))
    }

    @Test
    fun `resolvePictureViewerPages resolves post siblings, standalone pictures, and missing tasks`() {
        val pic2 = task(9, "Dog", "Dog.webp", "image/webp", "https://x.com/someone/status/9")
        val all = tasks + pic2

        // Post mode starts at the tapped sibling in saved order
        val postPages = resolvePictureViewerPages(all, taskId = 3L, post = true)!!
        assertEquals(listOf(2L, 3L, 4L), postPages.tasks.map { it.id })
        assertEquals(1, postPages.startIndex)

        // Single mode swipes across standalone pictures newest first
        val singlePages = resolvePictureViewerPages(all, taskId = 8L, post = false)!!
        assertEquals(listOf(9L, 8L), singlePages.tasks.map { it.id })
        assertEquals(1, singlePages.startIndex)

        // Missing task returns null
        assertNull(resolvePictureViewerPages(all, taskId = 999L, post = false))
    }
}
