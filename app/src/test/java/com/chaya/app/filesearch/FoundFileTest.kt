package com.chaya.app.filesearch

import com.chaya.app.SharedFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Cross-platform parity tests for [FoundFile.parse] backed by `desktop/core/tests/fixtures/files-parity.json`. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FoundFileTest {

    private fun sourceFor(place: String): FileSource =
        if (place == "known") FileSource.MINE else FileSource.entries.first { it.id == place }

    private fun expectedProblem(kind: String): SearchProblem = when (kind) {
        "network" -> SearchProblem.NETWORK
        "rate_limited" -> SearchProblem.RATE_LIMITED
        "unavailable" -> SearchProblem.UNAVAILABLE
        else -> error("Unknown expected_error: $kind")
    }

    private fun expectedFoundAs(value: String): FoundAs = when (value) {
        "file" -> FoundAs.FILE
        "video_page" -> FoundAs.VIDEO_PAGE
        "page" -> FoundAs.PAGE
        "torrent" -> FoundAs.TORRENT
        else -> error("Unknown found_as: $value")
    }

    @Test
    fun `shared files parity fixture matches`() {
        val fixture = SharedFixtures.load("files-parity.json")
        val cases = fixture.objList("cases")
        assertTrue(cases.isNotEmpty())

        for (case in cases) {
            val name = case.str("name")
            val source = sourceFor(case.str("place"))
            val rawJson = if (case.contains("raw_input")) case.str("raw_input") else case.obj("input").toJsonString()

            if (case.contains("expected_error")) {
                val expected = expectedProblem(case.str("expected_error"))
                val actual = assertThrows("$name: expected FileSearchException", FileSearchException::class.java) {
                    FoundFile.parse(source, rawJson)
                }.problem
                assertEquals("$name: error", expected, actual)
                continue
            }

            val files = FoundFile.parse(source, rawJson)
            val expectedFiles = case.objList("expected_files")
            assertEquals("$name: files len", expectedFiles.size, files.size)

            for (i in expectedFiles.indices) {
                val actual = files[i]
                val exp = expectedFiles[i]
                assertEquals("$name[$i]: name", exp.str("name"), actual.name)
                assertEquals("$name[$i]: url", exp.str("url"), actual.url)
                assertEquals("$name[$i]: kind", exp.optStr("kind"), actual.kind?.id)
                assertEquals("$name[$i]: score", exp.int("score"), actual.score)
                assertEquals("$name[$i]: found_as", expectedFoundAs(exp.str("found_as")), actual.foundAs)
                assertEquals("$name[$i]: size", exp.optLong("size"), actual.sizeBytes)
                assertEquals("$name[$i]: duration", exp.optDouble("duration"), actual.durationSeconds)
                assertEquals("$name[$i]: date", exp.optLong("date"), actual.dateSeconds)
                assertEquals("$name[$i]: thumbnail", exp.optStr("thumbnail"), actual.thumbnailUrl)
                assertEquals("$name[$i]: seeds", exp.optInt("seeds"), actual.seeds)
            }
        }
    }

    @Test
    fun `non-finite duration normalizes to null`() {
        val found = FoundFile.parse(
            FileSource.ARCHIVE,
            """{"results": [
                {"name": "inf.mp4", "url": "https://archive.org/download/e/inf.mp4", "duration": "Infinity"},
                {"name": "overflow.mp4", "url": "https://archive.org/download/e/overflow.mp4", "duration": "1e309"}
            ]}""",
        )
        assertEquals(2, found.size)
        assertNull(found[0].durationSeconds)
        assertNull(found[1].durationSeconds)
    }
}
