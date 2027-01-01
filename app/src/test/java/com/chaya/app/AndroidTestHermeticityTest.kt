package com.chaya.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Keeps default on-device tests (`app/src/androidTest`) hermetic:
 * - No non-`@LiveNetwork` test may silently skip via `Assume.assumeNoException`.
 * - No non-`@LiveNetwork` test may contain hardcoded external `http://` or `https://` URLs.
 * - Speech on-device tests must clean up their model and sample files in `@After`, and release Parakeet in `finally` and
 *   TinyASR in `@After`.
 */
class AndroidTestHermeticityTest {

    private val urlPattern = Regex("""https?://[^\s"'`<>)\]]+""")

    private fun isAllowedLocalOrExampleHost(rawUrl: String): Boolean {
        val authority = rawUrl.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
        val host = if (authority.startsWith("[")) {
            authority.substringAfter('[').substringBefore(']').lowercase()
        } else {
            authority.substringBefore(':').lowercase()
        }
        return host == "localhost" ||
            host == "127.0.0.1" ||
            host == "::1" ||
            host == "example.com" ||
            host == "example.org" ||
            host == "example.net" ||
            host.endsWith(".example") ||
            host.endsWith(".example.com")
    }

    /**
     * Returns line numbers (1-based) in [lines] that belong to a `@LiveNetwork`-annotated test method or class.
     */
    private fun liveNetworkLines(lines: List<String>): Set<Int> {
        val covered = mutableSetOf<Int>()
        var i = 0
        while (i < lines.size) {
            if (lines[i].trim() == "@LiveNetwork") {
                var j = i
                // Advance past annotations and declaration to opening brace.
                while (j < lines.size && !lines[j].contains('{')) {
                    covered += (j + 1)
                    j++
                }
                if (j < lines.size) {
                    var depth = 0
                    while (j < lines.size) {
                        covered += (j + 1)
                        depth += lines[j].count { it == '{' } - lines[j].count { it == '}' }
                        j++
                        if (depth <= 0) break
                    }
                }
                i = j
            } else {
                i++
            }
        }
        return covered
    }

    @Test
    fun `no non-LiveNetwork androidTest calls assumeNoException or hits hardcoded external URLs`() {
        val sources = File("src/androidTest/java")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .toList()
        assertTrue("No androidTest sources found from ${File(".").absolutePath}", sources.isNotEmpty())

        val assumeViolations = mutableListOf<String>()
        val externalUrlViolations = mutableListOf<String>()

        for (file in sources) {
            val lines = file.readLines()
            val liveLines = liveNetworkLines(lines)
            lines.forEachIndexed { index, rawLine ->
                val lineNumber = index + 1
                val trimmed = rawLine.trimStart()
                if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) return@forEachIndexed
                if (lineNumber in liveLines) return@forEachIndexed

                if ("assumeNoException" in rawLine) {
                    assumeViolations += "${file.path}:$lineNumber"
                }
                for (match in urlPattern.findAll(rawLine)) {
                    val url = match.value.trimEnd('.', ',', ';')
                    if (!isAllowedLocalOrExampleHost(url)) {
                        externalUrlViolations += "${file.path}:$lineNumber ($url)"
                    }
                }
            }
        }

        assertTrue(
            "Non-@LiveNetwork androidTest files must not silently skip with assumeNoException: $assumeViolations",
            assumeViolations.isEmpty(),
        )
        assertTrue(
            "Non-@LiveNetwork androidTest files must not hardcode external URLs: $externalUrlViolations",
            externalUrlViolations.isEmpty(),
        )
    }

    @Test
    fun `live YouTube player benchmark is annotated with LiveNetwork and has no Assume skip`() {
        val file = File("src/androidTest/java/com/chaya/app/platform/EngineOnDeviceTest.kt")
        val content = file.readText()
        assertTrue(
            "EngineOnDeviceTest must annotate theSolverPreprocessesTheCurrentYouTubePlayerInReasonableTime with @LiveNetwork",
            Regex("""@LiveNetwork\s+@Test\s+fun\s+theSolverPreprocessesTheCurrentYouTubePlayerInReasonableTime\b""")
                .containsMatchIn(content),
        )
        assertTrue(
            "EngineOnDeviceTest must not silently skip with assumeNoException",
            "assumeNoException" !in content,
        )
    }

    @Test
    fun `speech on-device tests clean up downloaded models and sample audio in After and release Parakeet in finally`() {
        val parakeet = File("src/androidTest/java/com/chaya/app/speech/ParakeetOnDeviceTest.kt").readText()
        val whisper = File("src/androidTest/java/com/chaya/app/speech/WhisperOnDeviceTest.kt").readText()

        val tinyAsr = File("src/androidTest/java/com/chaya/app/speech/TinyAsrOnDeviceTest.kt").readText()

        for ((name, source, sample) in listOf(
            Triple("ParakeetOnDeviceTest", parakeet, "jfk.m4a"),
            Triple("WhisperOnDeviceTest", whisper, "jfk.m4a"),
            Triple("TinyAsrOnDeviceTest", tinyAsr, "hindi.m4a"),
        )) {
            assertTrue("$name must declare @After cleanup", "@After" in source)
            assertTrue(
                "$name @After must delete context.filesDir/speech",
                """File(context.filesDir, "speech").deleteRecursively()""" in source,
            )
            assertTrue(
                "$name @After must delete context.cacheDir/$sample",
                """File(context.cacheDir, "$sample").delete()""" in source,
            )
        }
        assertTrue(
            "ParakeetOnDeviceTest must release Parakeet in a finally block",
            Regex("""finally\s*\{\s*Parakeet\.release\(\)\s*\}""").containsMatchIn(parakeet),
        )
        assertTrue(
            "TinyAsrOnDeviceTest must release TinyASR in @After",
            Regex("""@After\s+fun tearDown\(\)\s*\{\s*TinyAsr\.release\(\)""").containsMatchIn(tinyAsr),
        )
    }
}
