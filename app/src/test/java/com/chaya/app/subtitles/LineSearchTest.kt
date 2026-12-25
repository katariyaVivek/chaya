package com.chaya.app.subtitles

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale

/** Every line said, searched as Chaya for Windows searches it (`desktop/core/src/search.rs`'s tests). */
class LineSearchTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun srt(vararg lines: Pair<Long, String>): String {
        fun time(ms: Long) = "00:%02d:%02d,%03d".format(ms / 60_000, ms / 1000 % 60, ms % 1000)
        return lines.withIndex().joinToString("") { (i, line) ->
            "${i + 1}\n${time(line.first)} --> ${time(line.first + 2000)}\n${line.second}\n\n"
        }
    }

    private fun video(id: Long) = LineSearch.Video(id, "Video $id")

    private fun texts(results: LineSearch.Results) = results.hits.map { Triple(it.id, it.start, it.text) }

    /** The text the marks cover, as the screen marks it. */
    private fun marked(hit: LineSearch.Hit) = hit.marks.map { hit.text.substring(it) }

    private fun oneVideo(vararg lines: Pair<Long, String>): LineSearch {
        val dir = folder.newFolder()
        File(dir, "1.en.srt").writeText(srt(*lines))
        return LineSearch(dir).apply { refresh(listOf(video(1))) }
    }

    @Test
    fun `superscripts, fractions and Roman numerals are found as written and as typed plainly`() {

        val index = oneVideo(
            1000L to "The room is 12 m² wide.",
            3000L to "Add ½ cup of water.",
            5000L to "Act Ⅳ begins now.",
        )

        val area = index.search("m²")
        assertEquals(listOf(Triple(1L, 1000L, "The room is 12 m² wide.")), texts(area))
        assertEquals(listOf("m²"), marked(area.hits[0]))
        assertEquals(area, index.search("m2"))

        val half = index.search("½")
        assertEquals(listOf(Triple(1L, 3000L, "Add ½ cup of water.")), texts(half))
        assertEquals(listOf("½"), marked(half.hits[0]))

        val act = index.search("Ⅳ")
        assertEquals(listOf(Triple(1L, 5000L, "Act Ⅳ begins now.")), texts(act))
        assertEquals(listOf("Ⅳ"), marked(act.hits[0]))
    }

    @Test
    fun `a line is found when it holds every word in any order`() {
        val index = oneVideo(
            1000L to "This is a walk in the park.",
            5000L to "The park is quiet.",
            9000L to "We walk home,\nthrough the PARK.",
            13000L to "Nothing here.",
        )

        assertEquals(
            listOf(Triple(1L, 1000L, "This is a walk in the park."), Triple(1L, 9000L, "We walk home,\nthrough the PARK.")),
            texts(index.search("park walk")),
        )
        assertEquals(3, index.search("PARK").total)
        assertEquals(0, index.search("walking").total)
        assertEquals(LineSearch.Results(), index.search(""))
        // Words are not found across two lines
        assertEquals(0, index.search("quiet we").total)
    }

    @Test
    fun `what matched is marked in the line's own text`() {
        val index = oneVideo(1000L to "Le café de l'École, CAFÉ crème", 3000L to "Straße und Strasse", 5000L to "😀 café")

        val found = index.search("cafe ecole")
        assertEquals(listOf(3 until 7, 13 until 18, 20 until 24), found.hits[0].marks)
        assertEquals(listOf("café", "École", "CAFÉ"), marked(found.hits[0]))

        assertEquals(listOf("Straße", "Strasse"), marked(index.search("strasse").hits[0]))

        // The face before it is two of a string's characters
        val cafes = index.search("café")
        assertEquals(listOf(listOf(3 until 7, 20 until 24), listOf(3 until 7)), cafes.hits.map { it.marks })
        assertEquals(listOf("café"), marked(cafes.hits[1]))

        // Words that overlap are one mark
        assertEquals(listOf(2 until 10), oneVideo(1000L to "a parkland").search("park land").hits[0].marks)
    }

    @Test
    fun `a word split or joined differently is there as typed`() {
        val index = oneVideo(
            1000L to "Spiderman is here",
            5000L to "The Spider-Man suit",
            9000L to "a spider",
            13000L to "man of the house",
            17000L to "Spider man, Spider-Man!",
            21000L to "3.5 metres",
        )
        val found = index.search("spiderman")
        assertEquals(listOf(1000L, 5000L, 17000L), found.hits.map { it.start })
        assertEquals(3 to false, found.total to found.closest)
        assertEquals(listOf("Spider-Man"), marked(found.hits[1]))

        // Whichever of the words it is, and whether or not a nearer spelling may be looked for
        val suit = listOf(Triple(1L, 5000L, "The Spider-Man suit"))
        val both = index.search("the spiderman", reach = LineSearch.Reach.CLOSEST)
        assertEquals(suit to false, texts(both) to both.closest)
        assertEquals(suit, texts(index.search("sp suit spiderman")))
        assertEquals(0, index.search("35", reach = LineSearch.Reach.CLOSEST).total)
    }

    @Test
    fun `the nearest lines are given only when none holds the words as typed`() {
        val index = oneVideo(
            1000L to "This is Madison Beer.",
            5000L to "Sing, Madeson!",
            9000L to "The mountain bikes are here",
            13000L to "I’d mount a bike",
            17000L to "Don’t. Spider man, look",
        )
        fun near(query: String) = index.search(query, reach = LineSearch.Reach.CLOSEST)

        // "Madeson" is there as typed, so "Madison" is not guessed at
        val typed = near("madeson")
        assertEquals(listOf(Triple(1L, 5000L, "Sing, Madeson!")) to false, texts(typed) to typed.closest)

        val guessed = near("medison")
        assertEquals(1 to true, guessed.total to guessed.closest)
        assertEquals(listOf("Madison"), marked(guessed.hits[0]))

        // The mark covers the whole word that is near, though only its start was typed; the other is as typed
        val bikes = near("bike mountian")
        assertEquals(listOf(Triple(1L, 9000L, "The mountain bikes are here")), texts(bikes))
        assertEquals(listOf("mountain", "bike"), marked(bikes.hits[0]))

        // Words split or joined differently
        assertEquals(listOf("Spider man"), marked(near("spiderman").hits[0]))
        assertEquals(listOf("Don’t"), marked(near("dont").hits[0]))

        // Only when it may, and never for nothing
        assertEquals(LineSearch.Results(), index.search("medison"))
        assertEquals(LineSearch.Results(), near("zeppelin"))
        assertEquals(LineSearch.Results(), near(" ... "))
        assertEquals(LineSearch.Results(), index.search("medison", among = setOf(2L), reach = LineSearch.Reach.CLOSEST))
    }

    @Test
    fun `the nearest lines are the nearest of every video, and come in order`() {
        val dir = folder.newFolder()
        File(dir, "1.en.srt").writeText(srt(1000L to "guitarists play"))
        File(dir, "2.en.srt").writeText(srt(1000L to "a guitar", 4000L to "no", 8000L to "my guitar"))
        File(dir, "3.en.srt").writeText(srt(1000L to "guitar, guitars"))
        // The start of "guitarists" is as near, but not a whole word: it comes first, and still gives way
        val index = LineSearch(dir).apply { refresh(listOf(video(1), video(3), video(2))) }

        val found = index.search("guitat", reach = LineSearch.Reach.CLOSEST)
        assertEquals(
            listOf(Triple(3L, 1000L, "guitar, guitars"), Triple(2L, 1000L, "a guitar"), Triple(2L, 8000L, "my guitar")),
            texts(found),
        )
        val some = index.search("guitat", reach = LineSearch.Reach.CLOSEST, most = 2)
        assertEquals(2 to 3, some.hits.size to some.total)
    }

    @Test
    fun `lines come by video in the order given, then by time across languages`() {
        val dir = folder.newFolder()
        File(dir, "1.en.srt").writeText(srt(1000L to "one walk", 9000L to "two walk"))
        File(dir, "1.fr.srt").writeText(srt(5000L to "une walk"))
        File(dir, "2.en.srt").writeText(srt(2000L to "walk on"))
        // Not subtitles: a video's chapters, and a file being written
        File(dir, "2.chapters").writeText("0\t1000\twalk\n1000\t2000\twalk\n")
        File(dir, "2.de.srt.part").writeText(srt(3000L to "walk"))
        val index = LineSearch(dir).apply { refresh(listOf(video(2), video(1))) }

        val found = index.search("walk")
        assertEquals(
            listOf(Triple(2L, 2000L, "walk on"), Triple(1L, 1000L, "one walk"), Triple(1L, 5000L, "une walk"), Triple(1L, 9000L, "two walk")),
            texts(found),
        )
        assertEquals(listOf("en", "en", "fr", "en"), found.hits.map { it.language })
        assertEquals("Video 1", found.hits[1].title)
        assertEquals(3000L, found.hits[1].end)
        assertEquals(2, found.videos)

        // Only the videos asked about
        assertEquals(listOf(Triple(2L, 2000L, "walk on")), texts(index.search("walk", among = setOf(2L))))
    }

    @Test
    fun `at most so many lines come back and the rest are counted`() {
        val index = oneVideo(*(0 until 300).map { it * 3000L to "Line $it of the walk" }.toTypedArray())

        val found = index.search("walk")
        assertEquals(LineSearch.MOST to 300, found.hits.size to found.total)
        assertEquals("Line 0 of the walk", found.hits[0].text)
        assertEquals(5, index.search("walk", most = 5).hits.size)
    }

    @Test
    fun `only subtitles that changed are read again`() {
        val dir = folder.newFolder()
        File(dir, "1.en.srt").writeText(srt(1000L to "an old line"))
        File(dir, "2.en.srt").writeText(srt(1000L to "another line"))
        // Another download's subtitles, which are not 1's
        File(dir, "11.en.srt").writeText(srt(1000L to "not this line"))
        val index = LineSearch(dir)
        val videos = listOf(video(1), video(2))

        assertEquals(2, index.refresh(videos))
        assertEquals("nothing changed", 0, index.refresh(videos))
        assertEquals(2, index.search("line").total)

        // 1's subtitles made again, and a translation beside them
        File(dir, "1.en.srt").writeText(srt(1000L to "a new line, longer"))
        File(dir, "1.fr.srt").writeText(srt(1000L to "une ligne"))
        assertEquals("1's two files, not 2's", 2, index.refresh(videos))
        assertEquals(listOf(Triple(1L, 1000L, "a new line, longer")), texts(index.search("new")))
        assertEquals(0, index.search("old").total)
        assertEquals(1, index.search("ligne").total)

        // 1 taken off the list: its lines go. A video added: its are read
        File(dir, "3.en.srt").writeText("WEBVTT\n\n00:01.000 --> 00:02.000\nthe third line\n")
        assertEquals(1, index.refresh(listOf(video(2), video(3))))
        assertEquals(
            listOf(Triple(2L, 1000L, "another line"), Triple(3L, 1000L, "the third line")),
            texts(index.search("line")),
        )

        // Subtitles deleted: the video stays, with nothing to find
        File(dir, "3.en.srt").delete()
        index.refresh(listOf(video(2), video(3)))
        assertEquals(0, index.search("third").total)
    }

    @Test
    fun `the files are looked at again only after a while, or when the videos change`() {
        val dir = folder.newFolder()
        File(dir, "1.en.srt").writeText(srt(1000L to "hello"))
        val index = LineSearch(dir)
        val videos = listOf(video(1))

        assertTrue(index.keepUp(videos, 10_000))
        assertFalse(index.keepUp(videos, 10_300))
        assertTrue(index.keepUp(videos, 10_000 + LineSearch.RECHECK_MS + 1))
        assertTrue(index.keepUp(listOf(LineSearch.Video(1, "Renamed")), 10_000 + LineSearch.RECHECK_MS + 2))
        assertEquals("Renamed", index.search("hello").hits[0].title)
    }

    private fun seedLargeIndex(): Pair<LineSearch, List<LineSearch.Video>> {
        // 100 videos of 1,000 lines each
        val dir = folder.newFolder()
        val videos = (0 until 100L).map { id ->
            File(dir, "$id.en.srt").writeText(
                srt(*(0 until 1000).map { it * 2000L to "Line $it of video $id, where we talk about things" }.toTypedArray())
            )
            video(id)
        }
        val index = LineSearch(dir).apply { refresh(videos) }
        return index to videos
    }

    @Test
    fun `a large index returns exact matches without re-reading unchanged files`() {
        val (index, videos) = seedLargeIndex()

        val found = index.search("talk 999")
        assertEquals(0, index.refresh(videos))
        assertEquals(100, found.total)
        assertEquals(100, found.hits.size)
    }

    @Test
    fun `benchmark large index search and refresh latency`() {
        Assume.assumeTrue(java.lang.Boolean.getBoolean("chaya.benchmarks"))

        val (index, videos) = seedLargeIndex()
        val warmup = 3
        val iterations = 15
        repeat(warmup) {
            index.search("talk 999")
            index.refresh(videos)
        }
        val samples = DoubleArray(iterations)
        var lastFound = LineSearch.Results()
        for (i in 0 until iterations) {
            val began = System.nanoTime()
            lastFound = index.search("talk 999")
            assertEquals(0, index.refresh(videos))
            samples[i] = (System.nanoTime() - began) / 1_000_000.0
        }
        samples.sort()
        val p50 = samples[iterations / 2]
        val p95 = samples[((iterations * 0.95).toInt()).coerceAtMost(iterations - 1)]

        println(
            String.format(
                Locale.US,
                "=== LineSearch Benchmark (100 videos, 100,000 lines) ===\nsearch + refresh : p50=%.2fms p95=%.2fms",
                p50,
                p95,
            ),
        )
        assertEquals(100, lastFound.total)
        // Generous, for a busy machine
        assertTrue("median search + refresh took ${p50}ms", p50 < 2_000.0)
    }
}
