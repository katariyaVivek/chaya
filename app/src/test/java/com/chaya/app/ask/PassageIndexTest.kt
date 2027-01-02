package com.chaya.app.ask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale

class PassageIndexTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun cue(index: Int, startSec: Int, endSec: Int, text: String): String {
        fun stamp(s: Int): String = String.format(Locale.ROOT, "%02d:%02d:%02d,000", s / 3600, (s % 3600) / 60, s % 60)
        return "$index\n${stamp(startSec)} --> ${stamp(endSec)}\n$text\n"
    }

    private fun srt(vararg entries: Triple<Int, Int, String>): String =
        entries.mapIndexed { idx, (start, end, text) -> cue(idx + 1, start, end, text) }.joinToString("\n")

    @Test
    fun `isQuestion distinguishes plain-word questions from short keyword lookups`() {
        // Short keywords stay in SaidRow mode
        assertFalse(AskQuery.isQuestion(""))
        assertFalse(AskQuery.isQuestion("   "))
        assertFalse(AskQuery.isQuestion("Elephant"))
        assertFalse(AskQuery.isQuestion("elefants"))
        assertFalse(AskQuery.isQuestion("sunset"))
        assertFalse(AskQuery.isQuestion("bread crust"))

        // Plain-word questions open the inline Ask panel
        assertTrue(AskQuery.isQuestion("Where did someone explain why bread needs to rest?"))
        assertTrue(AskQuery.isQuestion("why bread rests"))
        assertTrue(AskQuery.isQuestion("how do you season cast iron"))
        assertTrue(AskQuery.isQuestion("bread?"))
        // Words that ask nothing, however many, are an ordinary search
        assertFalse(AskQuery.isQuestion("gluten bench rest dough"))
        assertFalse(AskQuery.isQuestion("sourdough bread tutorial"))
        assertFalse(AskQuery.isQuestion("happy birthday my friend"))
        assertFalse(AskQuery.isQuestion("do not disturb"))
        // Only stop words -> not a valid question
        assertFalse(AskQuery.isQuestion("who is it?"))
    }

    @Test
    fun `stemming, accent folding, and bounded edit distance match natural variants and typos`() {
        val dir = tempFolder.newFolder("subtitles")
        File(dir, "1.en.srt").writeText(
            srt(
                Triple(0, 8, "Welcome to our bakery studio."),
                Triple(9, 17, "Let us inspect the dough on the wooden table."),
                Triple(18, 26, "Resting the dough relaxes the gluten before baking a café loaf."),
                Triple(27, 35, "Then slide it onto the hot stone."),
            ),
        )
        val index = PassageIndex(dir)
        index.refresh(listOf(AskVideo(1L, "Bakery Guide")))

        // Morphological variants: "rested" -> "rest", "baked" -> "bak" + accent folding "cafe" -> "café"
        val stemmed = index.search("Why is the cafe dough rested before it is baked?")
        assertEquals(1, stemmed.size)
        assertEquals(1L, stemmed.first().videoId)

        // Bounded edit distance: typo "glueten" matches "gluten"
        val typo = index.search("How does glueten behave in the dough?")
        assertEquals(1, typo.size)
        assertEquals(1L, typo.first().videoId)
    }

    @Test
    fun `excerpt shows the answering sentence rather than the window first line and plays just before it`() {
        val dir = tempFolder.newFolder("subtitles")
        File(dir, "1.en.srt").writeText(
            srt(
                Triple(0, 8, "Let us walk through the next step on the counter."),
                Triple(9, 17, "Keep your tools clean and within reach."),
                Triple(18, 26, "Check the kitchen clock before you begin."),
                Triple(27, 35, "Skip the bench rest and tight gluten tears the dough when shaping."),
                Triple(36, 44, "Then dust the basket lightly with rice flour."),
            ),
        )
        val index = PassageIndex(dir)
        index.refresh(listOf(AskVideo(1L, "Proofing Guide")))

        val moments = index.search("Why does skipping bench rest tear gluten dough?")
        assertEquals(1, moments.size)
        val m = moments.first()
        // Excerpt must show the answering sentence, NOT the first line of the window
        assertTrue("Expected answering sentence in excerpt, got: ${m.excerpt}", "bench rest" in m.excerpt)
        assertFalse("Excerpt should not be the generic first line", "next step on the counter" in m.excerpt)
        // Plays from just before the answering sentence (27s - 2s = 25s)
        assertEquals(27_000L, m.answerStartMs)
        assertEquals(25_000L, m.playAtMs)
        assertTrue(m.playAtMs < m.answerStartMs)
        assertTrue(m.playAtMs >= m.windowStartMs)
    }

    @Test
    fun `passage windows stay within 20 to 60 seconds for full transcripts`() {
        val dir = tempFolder.newFolder("subtitles")
        val cues = (0 until 20).map { i ->
            val text = if (i == 12) {
                "Polymerizing grapeseed oil past its smoke point creates a durable nonstick skillet finish."
            } else {
                "Step number $i continues preparing the kitchen workbench cleanly."
            }
            Triple(i * 10, i * 10 + 9, text)
        }
        File(dir, "1.en.srt").writeText(srt(*cues.toTypedArray()))
        val index = PassageIndex(dir)
        index.refresh(listOf(AskVideo(1L, "Skillet Guide")))

        val moments = index.search("How does grapeseed oil polymerize past its smoke point?")
        assertTrue(moments.isNotEmpty())
        val m = moments.first()
        val durationMs = m.windowEndMs - m.windowStartMs
        assertTrue("Window duration ${durationMs}ms should be >= 20s", durationMs >= PassageIndex.MIN_WINDOW_MS)
        assertTrue("Window duration ${durationMs}ms should be <= 60s", durationMs <= PassageIndex.MAX_WINDOW_MS)
    }

    @Test
    fun `per-video diversity cap prevents one video from filling the list when other videos match`() {
        val dir = tempFolder.newFolder("subtitles")
        // Video 1 has 4 distinct matching regions about gluten resting
        val v1Cues = mutableListOf<Triple<Int, Int, String>>()
        for (block in 0 until 4) {
            val base = block * 70
            v1Cues += Triple(base, base + 10, "Section $block begins with a quick overview.")
            v1Cues += Triple(base + 11, base + 25, "Resting sourdough dough lets gluten relax completely for shaping.")
            v1Cues += Triple(base + 26, base + 40, "Gluten relaxation prevents dough tearing during bench rest.")
            v1Cues += Triple(base + 41, base + 55, "Then continue to the next baking stage.")
        }
        File(dir, "1.en.srt").writeText(srt(*v1Cues.toTypedArray()))
        // Videos 2, 3, 4 also match
        for (vid in 2L..4L) {
            File(dir, "$vid.en.srt").writeText(
                srt(
                    Triple(0, 10, "Welcome to video $vid."),
                    Triple(11, 25, "Letting bread dough rest relaxes gluten strands before shaping."),
                    Triple(26, 38, "Cover it with a towel for twenty minutes."),
                ),
            )
        }
        val videos = (1L..4L).map { AskVideo(it, "Bread Video $it") }
        val index = PassageIndex(dir)
        index.refresh(videos)

        val moments = index.search("Why does bread dough need to rest for gluten shaping?")
        assertEquals(5, moments.size)
        val distinctVideos = moments.map { it.videoId }.toSet()
        assertEquals("All 4 matching videos must appear before any repeats", setOf(1L, 2L, 3L, 4L), distinctVideos)
        // Best first ordering
        for (i in 1 until moments.size) {
            assertTrue(moments[i - 1].score >= moments[i].score)
            assertEquals(i + 1, moments[i].rank)
        }
    }

    @Test
    fun `unrelated question returns empty list without guessing`() {
        val dir = tempFolder.newFolder("subtitles")
        File(dir, "1.en.srt").writeText(
            srt(
                Triple(0, 10, "Welcome to the sourdough baking guide."),
                Triple(11, 25, "Mix flour, water, salt, and starter in a large bowl."),
                Triple(26, 40, "Rest the dough on the bench until gluten relaxes."),
            ),
        )
        val index = PassageIndex(dir)
        index.refresh(listOf(AskVideo(1L, "Sourdough Guide")))

        val moments = index.search("How do you tune a cello bridge for orchestral concerts?")
        assertTrue("Expected empty list for unrelated question, got $moments", moments.isEmpty())
    }

    @Test
    fun `among filter restricts search to allowed video ids`() {
        val dir = tempFolder.newFolder("subtitles")
        File(dir, "1.en.srt").writeText(
            srt(
                Triple(0, 10, "Intro line."),
                Triple(11, 25, "Resting bread dough relaxes gluten strands."),
            ),
        )
        File(dir, "2.en.srt").writeText(
            srt(
                Triple(0, 10, "Intro line."),
                Triple(11, 25, "Bench rest keeps gluten from fighting back."),
            ),
        )
        val index = PassageIndex(dir)
        index.refresh(listOf(AskVideo(1L, "YouTube Bread"), AskVideo(2L, "Instagram Bread")))

        val onlySecond = index.search("Why does bread dough rest relax gluten?", among = setOf(2L))
        assertEquals(listOf(2L), onlySecond.map { it.videoId })

        val noneAllowed = index.search("Why does bread dough rest relax gluten?", among = emptySet())
        assertTrue(noneAllowed.isEmpty())
    }

    @Test
    fun `ranking stays fast across 300 transcripts`() {
        val dir = tempFolder.newFolder("subtitles")
        val videos = ArrayList<AskVideo>(300)
        for (i in 1..300) {
            val cues = (0 until 15).map { c ->
                val text = if (i == 247 && c == 8) {
                    "Raising walnut wood grain with distilled water pops loose fibers upright before sanding."
                } else {
                    "Transcript $i cue $c discusses general workshop notes, timing, tools, and careful habits."
                }
                Triple(c * 8, c * 8 + 7, text)
            }
            File(dir, "$i.en.srt").writeText(srt(*cues.toTypedArray()))
            videos += AskVideo(i.toLong(), "Workshop Video $i")
        }

        val index = PassageIndex(dir)
        index.refresh(videos)

        val startedNs = System.nanoTime()
        val moments = index.search("Why wipe walnut wood with distilled water before sanding?")
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L

        assertTrue("Expected target video 247 to rank first, got ${moments.map { it.videoId }}", moments.firstOrNull()?.videoId == 247L)
        assertTrue("Query over 300 transcripts took ${elapsedMs}ms (expected < 500ms)", elapsedMs < 500L)
    }
}
