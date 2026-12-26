package com.chaya.app.torrent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** Pure JVM tests for [TorrentFiles] symlink filtering, `.parts` exclusion, ordering, and zip threshold. */
class TorrentFilesTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun writeFile(root: File, relativePath: String, size: Int = 10): File =
        File(root, relativePath).apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(size))
        }

    @Test
    fun `wholeIn skips symlinked files pointing outside or inside the folder`() {
        val outside = temp.newFolder("private-app-data")
        val secret = writeFile(outside, "cookies.db", 200)

        val torrentDir = temp.newFolder("torrent")
        val realFile = writeFile(torrentDir, "movie.mkv", 100)
        Files.createSymbolicLink(File(torrentDir, "leak.mkv").toPath(), secret.toPath())
        Files.createSymbolicLink(File(torrentDir, "alias.mkv").toPath(), realFile.toPath())
        Files.createSymbolicLink(File(torrentDir, "broken.mkv").toPath(), File(outside, "missing.bin").toPath())

        val result = TorrentFiles.wholeIn(torrentDir)

        assertEquals(listOf(realFile), result)
    }

    @Test
    fun `wholeIn skips symlinked directories pointing outside the folder`() {
        val outside = temp.newFolder("outside-dir")
        writeFile(outside, "nested/secret.mp4", 500)

        val torrentDir = temp.newFolder("torrent-with-linked-dir")
        val realFile = writeFile(torrentDir, "sub/real.mp4", 50)
        Files.createSymbolicLink(File(torrentDir, "linked").toPath(), outside.toPath())

        val result = TorrentFiles.wholeIn(torrentDir)

        assertEquals(listOf(realFile), result)
    }

    @Test
    fun `wholeIn ignores hidden parts files`() {
        val torrentDir = temp.newFolder("torrent-with-parts")
        val video = writeFile(torrentDir, "Film/video.mkv", 300)
        writeFile(torrentDir, "Film/.12345.parts", 500)
        val regularParts = writeFile(torrentDir, "Film/notes.parts", 10)

        val result = TorrentFiles.wholeIn(torrentDir)

        assertEquals(listOf(video, regularParts), result)
    }

    @Test
    fun `wholeIn returns empty list for empty or symlink-and-parts-only folders`() {
        val emptyDir = temp.newFolder("empty-torrent")
        assertTrue(TorrentFiles.wholeIn(emptyDir).isEmpty())

        val outside = temp.newFolder("outside-only")
        val secret = writeFile(outside, "secret.txt", 100)
        val linkedOnlyDir = temp.newFolder("symlink-only-torrent")
        Files.createSymbolicLink(File(linkedOnlyDir, "secret.txt").toPath(), secret.toPath())
        Files.createSymbolicLink(File(linkedOnlyDir, "outside").toPath(), outside.toPath())
        writeFile(linkedOnlyDir, ".leftover.parts", 40)

        assertTrue(TorrentFiles.wholeIn(linkedOnlyDir).isEmpty())
    }

    @Test
    fun `wholeIn orders picture albums by path even when a later picture is larger`() {
        val torrentDir = temp.newFolder("picture-album")
        val third = writeFile(torrentDir, "c/3.webp", 5_000)
        val first = writeFile(torrentDir, "A/1.png", 10)
        val second = writeFile(torrentDir, "b/2.jpg", 200)

        val result = TorrentFiles.wholeIn(torrentDir)

        assertEquals(listOf(first, second, third), result)
    }

    @Test
    fun `wholeIn places the largest non-picture file first and keeps the rest in path order`() {
        val torrentDir = temp.newFolder("mixed-torrent")
        val readme = writeFile(torrentDir, "a/readme.txt", 20)
        val poster = writeFile(torrentDir, "b/poster.jpg", 50)
        val film = writeFile(torrentDir, "z/film.mkv", 1_000)
        val subtitles = writeFile(torrentDir, "c/subs.srt", 30)

        val result = TorrentFiles.wholeIn(torrentDir)

        assertEquals(listOf(film, readme, poster, subtitles), result)
    }

    @Test
    fun `needZip respects MOST_TILES threshold for non-pictures and returns false for picture sets`() {
        val nonPicturesAtLimit = (1..100).map { File("file-$it.dat") }
        val nonPicturesOverLimit = (1..101).map { File("file-$it.dat") }
        val picturesOverLimit = (1..101).map { File("photo-$it.jpg") }
        val mixedOverLimit = (1..100).map { File("photo-$it.jpg") } + File("readme.txt")

        assertFalse(TorrentFiles.needZip(nonPicturesAtLimit))
        assertTrue(TorrentFiles.needZip(nonPicturesOverLimit))
        assertFalse(TorrentFiles.needZip(picturesOverLimit))
        assertTrue(TorrentFiles.needZip(mixedOverLimit))
    }
}
