package com.chaya.app.speech

import com.chaya.app.SharedFixtures
import com.chaya.app.download.LocalHttpsTestHelper
import com.chaya.app.subtitles.SubtitleLine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale

/**
 * `speech::whisper::parse` and `speech::lines`, ported with Windows' tests and its recorded whisper.cpp output (read
 * from `desktop/core/tests/fixtures`, one copy for both apps); the models fetched as pinned; 16 kHz sound; a job.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeechTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val server = MockWebServer()

    @After
    fun tearDown() = server.shutdown()

    private fun fixture(name: String) = File("../desktop/core/tests/fixtures/$name").readText()

    /** Words said one after another from [start], each over [each] ms, with [gap] between them. */
    private fun said(text: String, start: Long, each: Long, gap: Long): List<Word> {
        var at = start
        return text.split(' ').map { w -> Word(w, at, at + each, 0.9f).also { at += each + gap } }
    }

    private fun transcript(language: String, segments: List<List<Word>>) = Transcript(
        language,
        segments.map { words -> Segment(words.first().start, words.last().end, words.joinToString(" ") { it.text.trim() }, words) },
    )

    private fun texts(lines: List<SubtitleLine>) = lines.map { it.text }

    private fun gapAfter(text: String, word: String): Float {
        val line = said(text, 0, 300, 50)
        val at = line.indexOfFirst { it.text == word } + 1
        return SpeechLines.score(line, at, SpeechLines.Words.of("en"))
    }

    // ── whisper.cpp's JSON ──

    @Test
    fun `whisper cpp's JSON is read into segments and words`() {
        val transcript = WhisperJson.parse(fixture("whisper-jfk.json"))!!
        assertEquals("en", transcript.language)
        assertEquals(2, transcript.segments.size)
        val first = transcript.segments[0]
        assertEquals(0L to 7_600L, first.start to first.end)
        assertEquals("And so my fellow Americans,", first.text)
        assertEquals("pieces of a word put back together", listOf("And", "so", "my", "fellow", "Americans,"), first.words.map { it.text })
        assertEquals(3_200L to 4_400L, first.words[4].start to first.words[4].end)
        assertEquals("the least sure piece", 0.71f, first.words[4].p, 0.001f)
        assertEquals("ask", transcript.segments[1].words.first().text)
    }

    @Test
    fun `a word starts at its DTW time and ends at its punctuation or soon after`() {
        val words = WhisperJson.parse(fixture("whisper-columbia.json"))!!.segments.flatMap { it.words }
        fun find(text: String) = words.first { it.text == text }
        assertEquals(1_820L to 2_880L, find("Americans,").let { it.start to it.end })
        assertEquals(3_580L, find("this").start)
        val news = find("news")
        assertEquals(4_920L, news.start)
        assertTrue("$news", news.end in 5_101..5_999)
        words.zipWithNext().forEach { (a, b) -> assertTrue("$a $b", a.start <= a.end && a.end <= b.start) }
    }

    @Test
    fun `a recorded speech comes out in short lines that follow it`() {
        val transcript = WhisperJson.parse(fixture("whisper-columbia.json"))!!
        val lines = transcript.lines()
        assertEquals(39, transcript.segments.size)
        assertTrue("${lines.size} lines", lines.size >= 70)
        val said = transcript.segments.flatMap { it.text.split(' ').filter(String::isNotBlank) }
        val shown = lines.flatMap { it.text.split(' ').filter(String::isNotBlank) }
        assertEquals("every word, once, in order", said, shown)
        lines.zipWithNext().forEach { (a, b) -> assertTrue("$a $b", a.start < a.end && a.end <= b.start) }
        for (line in lines) {
            assertTrue("$line", !line.text.contains(' ') || line.text.codePointCount(0, line.text.length) <= 44)
            assertTrue("$line", line.end - line.start <= 5_500)
            for (word in listOf("the", "a", "of", "to", "our")) assertFalse("$line", line.text.endsWith(" $word"))
        }
        assertTrue("a pause after a comma", texts(lines).contains("My fellow Americans,"))
        assertTrue("not where whisper.cpp's segment ended", texts(lines).none { it.endsWith("overlook the") })
    }

    @Test
    fun `without DTW times lines are cut by whisper cpp's own`() {
        val parsed = WhisperJson.parse(fixture("whisper-jfk.json"))!!
        val transcript = parsed.copy(segments = parsed.segments + Segment(11_000, 12_000, "[BLANK_AUDIO]"))
        val lines = transcript.lines()
        assertEquals(
            listOf("And so my fellow Americans,", "ask not what your country can do for you,", "ask what you can do for your country."),
            texts(lines),
        )
        assertEquals(0L, lines[0].start)
        assertEquals(11_000L + 300, lines[2].end)
    }

    @Test
    fun `a line said over and over is kept once`() {
        val said = listOf(
            "We walked to the river.", "And then we sat down.", "And then we sat down", "and then we sat down.",
            "The water was cold.", "And then we sat down.",
        )
        val segments = said.mapIndexed { i, text -> """{"offsets": {"from": ${i * 2000}, "to": ${i * 2000 + 2000}}, "text": "$text", "tokens": []}""" }
        val json = """{"result": {"language": "en"}, "transcription": [${segments.joinToString(",")}]}"""
        assertEquals(
            "a repeat right after is left out; the same line later is kept",
            listOf("We walked to the river.", "And then we sat down.", "The water was cold.", "And then we sat down."),
            WhisperJson.parse(json)!!.segments.map { it.text },
        )
    }

    @Test
    fun `what JSON has no word for is still read`() {
        val json = "{\"result\": {\"language\": \"de\"}, \"transcription\": [{\"offsets\": {\"from\": 0, \"to\": 1000}," +
            "\"text\": \" Hallo\u0007\", \"tokens\": [{\"text\": \" Hallo\", \"offsets\": {\"from\": 0, \"to\": 900}," +
            "\"p\": -nan, \"t_dtw\": -1}]}]}"
        val transcript = WhisperJson.parse(json)!!
        assertEquals("de", transcript.language)
        assertEquals("Hallo", transcript.segments[0].words[0].text)
        assertEquals(0f, transcript.segments[0].words[0].p)
        assertNull(WhisperJson.parse("not json"))
        assertNull(WhisperJson.parse("{\"result\": {}}"))
    }

    // ── Lines ──

    @Test
    fun `a line that fits is left whole`() {
        assertEquals(
            listOf("Ask not what your country can do for you."),
            texts(transcript("en", listOf(said("Ask not what your country can do for you.", 0, 300, 50))).lines()),
        )
    }

    @Test
    fun `sentences end lines but Mr and initials do not`() {
        val t = transcript("en", listOf(said("It rained all day. Then Mr. Smith and John F. Kennedy came.", 0, 250, 20)))
        assertEquals(listOf("It rained all day.", "Then Mr. Smith and John F. Kennedy came."), texts(t.lines()))
    }

    @Test
    fun `a clear pause ends a line, and after of or the only a long one`() {
        val words = said("we waited for the bus", 0, 250, 20) + said("and nobody came at all", 3_000, 250, 20)
        assertEquals(listOf("we waited for the bus", "and nobody came at all"), texts(transcript("en", listOf(words)).lines()))
        val short = said("we are all thinking of", 0, 250, 20) + said("the families", 2_080, 400, 20)
        assertEquals(listOf("we are all thinking of the families"), texts(transcript("en", listOf(short)).lines()))
        val long = said("we are all thinking of", 0, 250, 20) + said("the families", 3_000, 400, 20)
        assertEquals(listOf("we are all thinking of", "the families"), texts(transcript("en", listOf(long)).lines()))
    }

    @Test
    fun `gaps score as Windows scores them`() {
        val shuttle = "Mission Control lost contact with our space shuttle Columbia."
        assertTrue(gapAfter(shuttle, "contact") > gapAfter(shuttle, "space"))
        assertTrue(gapAfter(shuttle, "contact") > gapAfter(shuttle, "lost"))
        val comma = "the people who came yesterday, saw everything we built for them"
        assertTrue(gapAfter(comma, "yesterday,") > gapAfter(comma, "came"))
        assertTrue(gapAfter(comma, "yesterday,") > gapAfter(comma, "saw"))
        val but = "she wanted to stay much longer but the train was leaving soon"
        assertTrue(gapAfter(but, "longer") > gapAfter(but, "much"))
        assertTrue(gapAfter(but, "longer") > gapAfter(but, "but"))
        val the = "we drove all the way down to the river every single summer"
        assertTrue(gapAfter(the, "the") < gapAfter(the, "all"))
        assertTrue(gapAfter(the, "to") < gapAfter(the, "down"))
        val house = "they all came to see the beautiful house we built last summer"
        assertTrue(gapAfter(house, "beautiful") < gapAfter(house, "house"))
        val three = "they built three houses near the lake"
        assertTrue(gapAfter(three, "three") < gapAfter(three, "houses"))
        val alpha = "alpha bravo charlie delta echo foxtrot golf hotel india juliet"
        assertTrue(gapAfter(alpha, "echo") > gapAfter(alpha, "charlie"))
        assertTrue(gapAfter(alpha, "charlie") > gapAfter(alpha, "alpha"))
        assertTrue(gapAfter(alpha, "india") < gapAfter(alpha, "golf"))
    }

    @Test
    fun `a longer pause scores higher`() {
        val en = SpeechLines.Words.of("en")
        fun gap(pause: Long) = SpeechLines.score(said("one two three", 0, 250, 20) + said("four five six", 790 + pause, 250, 20), 3, en)
        assertTrue(gap(300) > gap(20))
        assertTrue(gap(600) > gap(300))
    }

    @Test
    fun `a long sentence is cut until every line fits`() {
        val t = transcript(
            "en",
            listOf(
                said(
                    "and so my fellow Americans the time has come for all of us to ask what we can do for our " +
                        "country and what our country can do for the world we share with everyone else",
                    0, 280, 30,
                ),
            ),
        )
        val lines = t.lines()
        assertTrue("${texts(lines)}", lines.size >= 4)
        for (line in lines) {
            assertTrue(line.text, line.text.length <= SpeechLines.MOST_CHARS)
            assertTrue("$line", line.end - line.start <= SpeechLines.LONGEST + SpeechLines.EARLY + SpeechLines.LATE)
            for (word in listOf("the", "of", "to", "our")) assertFalse(line.text, line.text.endsWith(" $word"))
        }
        assertEquals(t.segments[0].text, texts(lines).joinToString(" "))
    }

    @Test
    fun `a tiny piece joins its closer neighbour`() {
        val first = said("Yes.", 0, 300, 0) + said("I think we should go there", 350, 250, 20)
        val t = transcript("en", listOf(first, said("Right now, before it rains.", 4_000, 250, 20)))
        assertEquals(listOf("Yes. I think we should go there", "Right now, before it rains."), texts(t.lines()))
    }

    @Test
    fun `lines show early and stay late without overlapping`() {
        val lines = transcript("en", listOf(said("The first line here.", 1_000, 250, 20), said("And the second one.", 2_200, 250, 20))).lines()
        assertEquals("0.2 s early", 800L, lines[0].start)
        assertEquals(2_060L, lines[0].end)
        assertEquals(2_060L, lines[1].start)
        assertEquals("0.3 s late", 2_200L + 4 * 270 - 20 + 300, lines[1].end)
        val lone = transcript("en", listOf(said("Hi there.", 5_000, 150, 0))).lines()
        assertEquals("at least a second where there is room", 4_800L to 5_800L, lone[0].start to lone[0].end)
    }

    @Test
    fun `Hindi does not start a line with a postposition`() {
        val words = SpeechLines.Words.of("hi")
        val line = said("हम सब ने मिलकर इस देश को आगे बढ़ाया है और हम आगे भी", 0, 300, 50)
        val beforeKo = line.indexOfFirst { it.text == "को" }
        assertTrue(SpeechLines.score(line, beforeKo, words) < SpeechLines.score(line, beforeKo + 1, words))
        val beforeAur = line.indexOfFirst { it.text == "और" }
        assertTrue(SpeechLines.score(line, beforeAur, words) > SpeechLines.score(line, beforeAur - 1, words))
        assertTrue(words.endsSentence("है।"))
        assertEquals("a word's marks are part of it", "है", SpeechLines.bare("है,"))
    }

    @Test
    fun `Chinese boosts clause openers and guards de, demonstratives, and yi-ge`() {
        val zh = SpeechLines.Words.of("zh")
        val s = said("我 很 喜 欢 这 部 电 影 但 是 时 间 太 长 了 所 以 没 看 完", 0, 200, 20)
        val beforeDanshi = s.indexOfFirst { it.text == "但" }
        assertTrue(SpeechLines.score(s, beforeDanshi, zh) > SpeechLines.score(s, beforeDanshi - 1, zh))
        assertTrue(SpeechLines.score(s, beforeDanshi, zh) > SpeechLines.score(s, beforeDanshi + 1, zh))

        val de = said("我 们 喜 欢 的 电 影 在 周 末 上 映 了", 0, 200, 20)
        val afterDe = de.indexOfFirst { it.text == "的" } + 1
        assertTrue(SpeechLines.score(de, afterDe, zh) < SpeechLines.score(de, afterDe + 2, zh))

        val zhege = said("我 们 都 觉 得 这 个 问 题 真 的 非 常 重 要", 0, 200, 20)
        val afterZhege = zhege.indexOfFirst { it.text == "个" } + 1
        val beforeZhege = zhege.indexOfFirst { it.text == "这" }
        assertTrue(SpeechLines.score(zhege, afterZhege, zh) < SpeechLines.score(zhege, beforeZhege, zh))

        val yige = said("他 们 找 到 一 个 好 办 法 解 决 问 题", 0, 200, 20)
        val betweenYiGe = yige.indexOfFirst { it.text == "一" } + 1
        assertTrue(SpeechLines.score(yige, betweenYiGe, zh) < SpeechLines.score(yige, betweenYiGe - 1, zh))
        assertTrue(SpeechLines.score(yige, betweenYiGe, zh) < SpeechLines.score(yige, betweenYiGe + 2, zh))

        val long = said("今 天 天 气 真 的 非 常 好 我 们 去 公 园 散 步 但 是 下 午 可 能 会 下 雨 所 以 还 是 带 把 伞 吧", 0, 200, 20)
        val lines = transcript("zh", listOf(long)).lines()
        assertTrue("${texts(lines)}", lines.size >= 2)
        for (line in lines) {
            assertTrue(line.text, line.text.codePointCount(0, line.text.length) <= SpeechLines.MOST_CHARS_CJK)
            assertTrue("$line", line.end - line.start <= SpeechLines.LONGEST + SpeechLines.EARLY + SpeechLines.LATE)
            assertFalse(line.text, line.text.endsWith("的"))
            assertFalse(line.text, line.text.endsWith("这个") || line.text.endsWith("那个"))
        }
        assertTrue("${texts(lines)}", lines.any { it.text.startsWith("但是") })
    }

    @Test
    fun `Japanese avoids breaking before particles, Thai splits on pauses, and silences are left out`() {
        val ja = SpeechLines.Words.of("ja")
        val s = said("今日 は とても いい 天気 です でも 午後 から 雨 が 降る かも しれません", 0, 200, 20)
        val beforeWa = s.indexOfFirst { it.text == "は" }
        val beforeDemo = s.indexOfFirst { it.text == "でも" }
        val beforeKara = s.indexOfFirst { it.text == "から" }
        assertTrue(SpeechLines.score(s, beforeWa, ja) < SpeechLines.score(s, beforeWa + 1, ja))
        assertTrue(SpeechLines.score(s, beforeKara, ja) < SpeechLines.score(s, beforeKara + 1, ja))
        assertTrue(SpeechLines.score(s, beforeDemo, ja) > SpeechLines.score(s, beforeDemo - 1, ja))
        val jaLines = transcript("ja", listOf(s)).lines()
        assertTrue("${texts(jaLines)}", jaLines.size >= 2)
        assertTrue("${texts(jaLines)}", jaLines.any { it.text.startsWith("でも") })
        for (l in jaLines) assertFalse(l.text, l.text.startsWith("は") || l.text.startsWith("から"))

        val th = said("วัน นี้ อา กาศ ดี มาก", 0, 200, 20) + said("เรา ไป เดิน เล่น ที่ สวน กัน เถอะ", 3_000, 200, 20)
        assertEquals(listOf("วันนี้อากาศดีมาก", "เราไปเดินเล่นที่สวนกันเถอะ"), texts(transcript("th", listOf(th)).lines()))

        val fallback = Transcript(
            "zh",
            listOf(Segment(0, 8_000, "今天天气非常好我们想去公园散步但是下午可能会下雨所以还是在家休息吧", emptyList())),
        )
        val fallbackLines = fallback.lines()
        assertTrue("${texts(fallbackLines)}", fallbackLines.size >= 2)
        assertEquals(fallback.segments[0].text, texts(fallbackLines).joinToString(""))

        val t = transcript("en", listOf(said("Hello there everyone.", 0, 300, 20)))
        val withSilence = t.copy(segments = t.segments + Segment(2_000, 9_000, "[BLANK_AUDIO]"))
        assertEquals(listOf("Hello there everyone."), texts(withSilence.lines()))
    }

    @Test
    fun `unspaced whisper tokens preserve boundaries, ASCII words, punctuation, and incomplete UTF-8`() {
        val json = """
            {"result": {"language": "zh"}, "transcription": [{
              "offsets": {"from": 0, "to": 3000},
              "text": " 我用 ChatGPT 写了代码，对吧？",
              "tokens": [
                {"text": " 我", "offsets": {"from": 0, "to": 200}, "p": 0.9, "t_dtw": 0},
                {"text": "用", "offsets": {"from": 200, "to": 400}, "p": 0.9, "t_dtw": 20},
                {"text": " Chat", "offsets": {"from": 400, "to": 700}, "p": 0.85, "t_dtw": 40},
                {"text": "GPT", "offsets": {"from": 700, "to": 900}, "p": 0.8, "t_dtw": 70},
                {"text": " 写", "offsets": {"from": 900, "to": 1100}, "p": 0.9, "t_dtw": 90},
                {"text": "了", "offsets": {"from": 1100, "to": 1300}, "p": 0.9, "t_dtw": 110},
                {"text": "代码", "offsets": {"from": 1300, "to": 1600}, "p": 0.9, "t_dtw": 130},
                {"text": "，", "offsets": {"from": 1600, "to": 1700}, "p": 0.9, "t_dtw": 160},
                {"text": "对", "offsets": {"from": 2000, "to": 2200}, "p": 0.9, "t_dtw": 200},
                {"text": "\uFFFD", "offsets": {"from": 2200, "to": 2300}, "p": 0.5, "t_dtw": 220},
                {"text": "吧", "offsets": {"from": 2300, "to": 2500}, "p": 0.9, "t_dtw": 230},
                {"text": "？", "offsets": {"from": 2500, "to": 2600}, "p": 0.9, "t_dtw": 250}
              ]
            }]}
        """.trimIndent()
        val transcript = WhisperJson.parse(json)!!
        assertEquals(
            listOf("我", "用", " ChatGPT", " 写", "了", "代码，", "对\uFFFD吧？"),
            transcript.segments[0].words.map { it.text },
        )
        assertEquals(listOf("我用 ChatGPT 写了代码，对\uFFFD吧？"), texts(transcript.lines()))
    }

    @Test
    fun `shared speech parity fixture matches Transcript and SpeechLines`() {
        val parity = SharedFixtures.load("speech-parity.json")

        for (case in parity.objList("parse_cases")) {
            val name = case.str("name")
            val raw = case.obj("json").toJsonString()
            val parsed = WhisperJson.parse(raw) ?: error("$name: WhisperJson.parse returned null")
            assertEquals("$name: language", case.str("expected_language"), parsed.language)
            val expectedSegments = case.objList("expected_segments")
            assertEquals("$name: segment count", expectedSegments.size, parsed.segments.size)
            for ((seg, expSeg) in parsed.segments.zip(expectedSegments)) {
                assertEquals("$name: seg.start", expSeg.long("start"), seg.start)
                assertEquals("$name: seg.end", expSeg.long("end"), seg.end)
                assertEquals("$name: seg.text", expSeg.str("text"), seg.text)
                val expWords = expSeg.objList("words")
                assertEquals("$name: word count", expWords.size, seg.words.size)
                for ((w, expW) in seg.words.zip(expWords)) {
                    assertEquals("$name: word.text", expW.str("text"), w.text)
                    assertEquals("$name: word.start", expW.long("start"), w.start)
                    assertEquals("$name: word.end", expW.long("end"), w.end)
                    assertEquals("$name: word.p", expW.double("p").toFloat(), w.p, 0.001f)
                }
            }
            assertEquals("$name: lines", case.strList("expected_lines"), texts(parsed.lines()))
        }

        for (case in parity.objList("lines_cases")) {
            val name = case.str("name")
            val language = case.str("language")
            val segments = case.objList("segments").map { s ->
                Segment(
                    start = s.long("start"),
                    end = s.long("end"),
                    text = s.str("text"),
                    words = s.objList("words").map { w ->
                        Word(w.str("text"), w.long("start"), w.long("end"), w.double("p").toFloat())
                    },
                )
            }
            val result = SpeechLines.lines(Transcript(language, segments))
            assertEquals("$name: lines", case.strList("expected_lines"), texts(result))
        }

        for (case in parity.objList("score_cases")) {
            val name = case.str("name")
            val words = SpeechLines.Words.of(case.str("language"))
            val at = case.int("at")
            fun makeLine(key: String) = case.strList(key).mapIndexed { i, text ->
                Word(text, i * 350L, i * 350L + 300L, 0.9f)
            }
            val sa = SpeechLines.score(makeLine("line_a"), at, words)
            val sb = SpeechLines.score(makeLine("line_b"), at, words)
            assertEquals("$name: score", sb, sa, 1e-5f)
        }

        for (case in parity.objList("bare_cases")) {
            val input = case.str("input")
            assertEquals("bare($input)", case.str("expected"), SpeechLines.bare(input))
        }

        for (case in parity.objList("ends_sentence_cases")) {
            val words = SpeechLines.Words.of(case.str("language"))
            val word = case.str("word")
            assertEquals("endsSentence($word)", case.bool("expected"), words.endsSentence(word))
        }
    }

    @Test
    fun `Turkish locale does not change case folding across speech entry points`() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val en = SpeechLines.Words.of("en")

            assertEquals("i", SpeechLines.bare("I"))
            assertEquals("inc", SpeechLines.bare("INC."))
            assertFalse("Inc. must remain an abbreviation under tr-TR", en.endsSentence("Inc."))
            assertFalse("INC. must remain an abbreviation under tr-TR", en.endsSentence("INC."))

            // Leading word "I" should still be recognized as leading in score() and lines().
            val lineUpper = said("We thought I would arrive soon", 0, 250, 20)
            val lineLower = said("We thought i would arrive soon", 0, 250, 20)
            assertEquals(
                SpeechLines.score(lineLower, 3, en),
                SpeechLines.score(lineUpper, 3, en),
                1e-5f,
            )

            // Abbreviation "Inc." should not split a line under tr-TR.
            val abbr = transcript("en", listOf(said("Acme Inc. shipped today.", 0, 250, 20)))
            assertEquals(listOf("Acme Inc. shipped today."), texts(SpeechLines.lines(abbr)))

            // Consecutive repeat detection in WhisperJson.parse must fold "I" to "i" under tr-TR.
            val json = """
                {
                  "result": {"language": "en"},
                  "transcription": [
                    {"offsets": {"from": 0, "to": 1000}, "text": "In India.", "tokens": [
                      {"text": " In", "offsets": {"from": 0, "to": 400}, "p": 0.9, "t_dtw": -1},
                      {"text": " India.", "offsets": {"from": 500, "to": 900}, "p": 0.9, "t_dtw": -1}
                    ]},
                    {"offsets": {"from": 1000, "to": 2000}, "text": "in india", "tokens": [
                      {"text": " in", "offsets": {"from": 1000, "to": 1400}, "p": 0.9, "t_dtw": -1},
                      {"text": " india", "offsets": {"from": 1500, "to": 1900}, "p": 0.9, "t_dtw": -1}
                    ]}
                  ]
                }
            """.trimIndent()
            val parsed = WhisperJson.parse(json)!!
            assertEquals(listOf("In India."), parsed.segments.map { it.text })
            assertEquals(listOf("In India."), texts(parsed.lines()))
        } finally {
            Locale.setDefault(previous)
        }
    }

    // ── Sound, models, a job ──

    @Test
    fun `sound becomes one channel at 16 kHz, in pieces`() {
        val pieces = mutableListOf<Pair<Int, Long>>()
        val sound = Sound16k(inRate = 48_000, channels = 2, chunkSamples = 16_000) { samples, at -> pieces += samples.size to at }
        // Two and a half seconds of a steady stereo sound at 48 kHz
        repeat(120_000) {
            sound.add(16_384)
            sound.add(0)
        }
        sound.finish()
        assertEquals(listOf(16_000 to 0L, 16_000 to 1_000L, 8_000 to 2_000L), pieces)
        var last = 0f
        Sound16k(32_000, 1, 10) { samples, _ -> last = samples.last() }.apply {
            repeat(20) { add(32_767) }
            finish()
        }
        assertEquals("channels averaged, scaled to -1..1", 1f, last, 0.001f)
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `a model is fetched once, carrying on from a part, and kept only when its sum is right`() = runTest {
        val model = ByteArray(10_000) { (it % 251).toByte() }
        val pin = SpeechModels.Pin("Test", "ggml-test.bin", model.size.toLong(), sha(model), server.url("/m/ggml-test.bin").toString())
        val dir = folder.newFolder()
        File(dir, "ggml-test.bin.part").writeBytes(model.copyOf(4_000))
        server.enqueue(MockResponse().setResponseCode(206).setBody(Buffer().write(model.copyOfRange(4_000, model.size))))
        val models = SpeechModels(dir)
        val file = models.fetchPinned(pin) { _, _ -> }
        assertTrue(file.readBytes().contentEquals(model))
        assertEquals("bytes=4000-", server.takeRequest().getHeader("Range"))
        // Here: not fetched again.
        models.fetchPinned(pin) { _, _ -> }
        assertEquals(1, server.requestCount)

        val wrong = SpeechModels.Pin("Wrong", "ggml-wrong.bin", model.size.toLong(), "0".repeat(64), server.url("/m/ggml-wrong.bin").toString())
        server.enqueue(MockResponse().setBody(Buffer().write(model)))
        val refused = runCatching { models.fetchPinned(wrong) { _, _ -> } }.exceptionOrNull()
        assertTrue("$refused", refused is ModelException)
        assertFalse("never kept", File(dir, "ggml-wrong.bin").exists())
        assertFalse(File(dir, "ggml-wrong.bin.part").exists())
    }

    @Test
    fun `https to http model redirect is refused even when injected client enables ssl redirects`() = runTest {
        val model = ByteArray(10_000) { (it % 251).toByte() }
        val dir = folder.newFolder()
        val httpsServer = MockWebServer()
        val httpTarget = MockWebServer()
        httpsServer.useHttps(LocalHttpsTestHelper.serverSocketFactory, false)
        httpsServer.start()
        val pin = SpeechModels.Pin("Test", "ggml-test.bin", model.size.toLong(), sha(model), httpsServer.url("/m/ggml-test.bin").toString())
        httpTarget.start()
        try {
            // Explicitly enable followSslRedirects on the injected client to verify SpeechModels normalizes it.
            val permissiveClient = LocalHttpsTestHelper.clientBuilder()
                .followSslRedirects(true)
                .build()
            val models = SpeechModels(
                dir = dir,
                client = permissiveClient,
                mirror = httpsServer.url("/m").toString().trimEnd('/'),
            )

            // 1. Direct fetchPinned() refuses HTTPS -> HTTP redirect.
            httpsServer.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", httpTarget.url("/ggml-test.bin").toString()),
            )
            httpTarget.enqueue(MockResponse().setBody(Buffer().write(model)))
            val pinnedError = runCatching { models.fetchPinned(pin) { _, _ -> } }.exceptionOrNull()
            assertTrue("$pinnedError", pinnedError is ModelException)
            assertEquals("cleartext target must never be contacted", 0, httpTarget.requestCount)
            assertFalse(File(dir, "ggml-test.bin").exists())
            assertFalse(File(dir, "ggml-test.bin.part").exists())

            // 2. Public fetch(SpeechModel) also refuses HTTPS -> HTTP redirect.
            httpsServer.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", httpTarget.url("/${SpeechModel.NANO.files.single().name}").toString()),
            )
            val fetchError = runCatching { models.fetch(SpeechModel.NANO) { _, _ -> } }.exceptionOrNull()
            assertTrue("$fetchError", fetchError is ModelException)
            assertEquals("cleartext target must never be contacted via fetch()", 0, httpTarget.requestCount)
            assertFalse(File(dir, "${SpeechModel.NANO.files.single().name}.part").exists())
        } finally {
            httpsServer.shutdown()
            httpTarget.shutdown()
        }
    }

    @Test
    fun `https to https model redirect succeeds and keeps the verified model`() = runTest {
        val model = ByteArray(10_000) { (it % 251).toByte() }
        val dir = folder.newFolder()
        val httpsServer = MockWebServer()
        httpsServer.useHttps(LocalHttpsTestHelper.serverSocketFactory, false)
        httpsServer.start()
        val pin = SpeechModels.Pin("Test", "ggml-test.bin", model.size.toLong(), sha(model), httpsServer.url("/m/ggml-test.bin").toString())
        try {
            val client = LocalHttpsTestHelper.clientBuilder().build()
            val models = SpeechModels(dir, client = client)
            httpsServer.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", httpsServer.url("/cdn/ggml-test.bin").toString()),
            )
            httpsServer.enqueue(MockResponse().setBody(Buffer().write(model)))

            val file = models.fetchPinned(pin) { _, _ -> }
            assertTrue(file.readBytes().contentEquals(model))
            assertEquals(2, httpsServer.requestCount)
        } finally {
            httpsServer.shutdown()
        }
    }

    @Test
    fun `oversized model response is rejected on content length, chunked stream, and resumed part`() = runTest {
        val model = ByteArray(10_000) { (it % 251).toByte() }
        val oversized = ByteArray(model.size + 4_096) { (it % 251).toByte() }
        val dir = folder.newFolder()
        val models = SpeechModels(dir)

        // 1. Fresh download with declared Content-Length > model.size is rejected before streaming.
        val declaredPin = SpeechModels.Pin("Declared", "declared.bin", model.size.toLong(), sha(model), server.url("/m/declared.bin").toString())
        server.enqueue(MockResponse().setBody(Buffer().write(oversized)))
        var declaredProgressCalls = 0
        val declaredErr = runCatching { models.fetchPinned(declaredPin) { _, _ -> declaredProgressCalls++ } }.exceptionOrNull()
        assertTrue("$declaredErr", declaredErr is ModelException)
        assertEquals("Content-Length overflow must reject before streaming", 0, declaredProgressCalls)
        assertFalse(File(dir, "declared.bin").exists())
        assertFalse(File(dir, "declared.bin.part").exists())

        // 2. Fresh chunked download (unknown Content-Length) exceeding model.size aborts before writing past model.size.
        val chunkedPin = SpeechModels.Pin("Chunked", "chunked.bin", model.size.toLong(), sha(model), server.url("/m/chunked.bin").toString())
        server.enqueue(MockResponse().setChunkedBody(Buffer().write(oversized), 2_048))
        var chunkedMaxDone = 0L
        val chunkedErr = runCatching {
            models.fetchPinned(chunkedPin) { done, _ -> chunkedMaxDone = maxOf(chunkedMaxDone, done) }
        }.exceptionOrNull()
        assertTrue("$chunkedErr", chunkedErr is ModelException)
        assertTrue("chunked overflow must not write past model.size (got $chunkedMaxDone)", chunkedMaxDone <= model.size.toLong())
        assertFalse(File(dir, "chunked.bin").exists())
        assertFalse(File(dir, "chunked.bin.part").exists())

        // 3. Resumed .part with declared 206 Content-Length + offset > model.size is rejected before streaming.
        val resumedDeclaredPin = SpeechModels.Pin("ResumedDeclared", "resumed-declared.bin", model.size.toLong(), sha(model), server.url("/m/resumed-declared.bin").toString())
        File(dir, "resumed-declared.bin.part").writeBytes(model.copyOf(4_000))
        val restOversized = ByteArray(model.size - 4_000 + 1) { (it % 251).toByte() }
        server.enqueue(MockResponse().setResponseCode(206).setBody(Buffer().write(restOversized)))
        var resumedDeclaredProgressCalls = 0
        val resumedDeclaredErr = runCatching {
            models.fetchPinned(resumedDeclaredPin) { _, _ -> resumedDeclaredProgressCalls++ }
        }.exceptionOrNull()
        assertTrue("$resumedDeclaredErr", resumedDeclaredErr is ModelException)
        assertEquals("resumed Content-Length overflow must reject before streaming", 0, resumedDeclaredProgressCalls)
        assertFalse(File(dir, "resumed-declared.bin").exists())
        assertFalse(File(dir, "resumed-declared.bin.part").exists())

        // 4. Resumed .part with chunked 206 stream exceeding model.size aborts before writing past model.size.
        val resumedChunkedPin = SpeechModels.Pin("ResumedChunked", "resumed-chunked.bin", model.size.toLong(), sha(model), server.url("/m/resumed-chunked.bin").toString())
        File(dir, "resumed-chunked.bin.part").writeBytes(model.copyOf(4_000))
        val restChunkedOversized = ByteArray(model.size - 4_000 + 4_096) { (it % 251).toByte() }
        server.enqueue(MockResponse().setResponseCode(206).setChunkedBody(Buffer().write(restChunkedOversized), 2_048))
        var resumedChunkedMaxDone = 0L
        val resumedChunkedErr = runCatching {
            models.fetchPinned(resumedChunkedPin) { done, _ -> resumedChunkedMaxDone = maxOf(resumedChunkedMaxDone, done) }
        }.exceptionOrNull()
        assertTrue("$resumedChunkedErr", resumedChunkedErr is ModelException)
        assertTrue(
            "resumed chunked overflow must not write past model.size (got $resumedChunkedMaxDone)",
            resumedChunkedMaxDone <= model.size.toLong(),
        )
        assertFalse(File(dir, "resumed-chunked.bin").exists())
        assertFalse(File(dir, "resumed-chunked.bin.part").exists())
    }

    @Test
    fun `making subtitles listens to each piece, shifts its times, and keeps the lines in the language heard`() = runBlocking {
        val dir = folder.newFolder()
        // The model, as if fetched before: only its size is looked at.
        RandomAccessFile(File(dir, SpeechModel.NANO.files.single().name), "rw").use { it.setLength(SpeechModel.NANO.size) }
        val kept = mutableListOf<Triple<Long, String, List<SubtitleLine>>>()
        val languagesAsked = mutableListOf<String?>()
        val jfk = WhisperJson.parse(fixture("whisper-jfk.json"))
        val scope = CoroutineScope(Dispatchers.IO)
        try {
            val jobs = SpeechJobs(
                scope = scope,
                models = SpeechModels(dir),
                decode = { _, onPiece ->
                    onPiece(FloatArray(10), 0)
                    onPiece(FloatArray(10), 300_000)
                    true
                },
                listen = { _, _, language, heard, _ ->
                    languagesAsked += language
                    heard(Far(50))
                    jfk
                },
                keep = { id, language, lines -> kept += Triple(id, language, lines); true },
            )
            jobs.start(12, Engine.OnPhone(SpeechModel.NANO), 600_000)
            withTimeout(10_000) { jobs.states.first { it[12] == Making.Idle && kept.isNotEmpty() } }
            val (id, language, lines) = kept.single()
            assertEquals(12L to "en", id to language)
            assertEquals(6, lines.size)
            assertEquals("the second piece's lines start 5 minutes in (0.2 s early)", 300_000L - SpeechLines.EARLY, lines[3].start)
            assertEquals("the language heard first is kept for the rest", listOf(null, "en"), languagesAsked)
        } finally {
            scope.cancel()
        }
    }
}
