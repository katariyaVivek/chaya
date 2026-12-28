package com.chaya.app.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Prevents Compose sources from calling `animateScrollToItem` without checking [com.chaya.app.ui.theme.LocalReducedMotion],
 * ensuring programmatic list auto-scroll snaps statically when Android's "Remove animations" setting is on.
 */
class ReducedMotionSourceTest {

    private val animateScrollCall = Regex("""\banimateScrollToItem\s*\(""")
    private val reducedMotionReference = Regex("""\bLocalReducedMotion\b""")

    private fun sources(): List<File> =
        File("src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
            .also { assertTrue("No sources found from ${File(".").absolutePath}", it.isNotEmpty()) }

    private fun stripComments(source: String): String =
        source
            .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)) { match ->
                match.value.map { if (it == '\n') '\n' else ' ' }.joinToString("")
            }
            .lines()
            .joinToString("\n") { line ->
                val idx = line.indexOf("//")
                if (idx >= 0) line.substring(0, idx) else line
            }

    internal fun hasUnguardedAnimateScrollToItem(source: String): Boolean {
        val cleaned = stripComments(source)
        return animateScrollCall.containsMatchIn(cleaned) && !reducedMotionReference.containsMatchIn(cleaned)
    }

    @Test
    fun `no Compose source calls animateScrollToItem without checking LocalReducedMotion`() {
        val violations = mutableListOf<String>()
        var filesChecked = 0
        for (file in sources()) {
            filesChecked++
            if (hasUnguardedAnimateScrollToItem(file.readText())) {
                violations += file.path
            }
        }
        assertTrue("Expected to scan Android Kotlin sources, checked $filesChecked", filesChecked >= 20)
        assertTrue(
            "Files calling `animateScrollToItem` without referencing `LocalReducedMotion` (snap with `scrollToItem` when reduced motion is on): $violations",
            violations.isEmpty(),
        )
    }

    @Test
    fun `guard catches unguarded animateScrollToItem and allows reduced-motion guarded scroll`() {
        val unguarded = """
            @Composable
            fun ExampleList(current: Int?) {
                val list = rememberLazyListState()
                LaunchedEffect(current) {
                    if (current != null && !list.isScrollInProgress) list.animateScrollToItem(current)
                }
            }
        """.trimIndent()
        assertTrue(hasUnguardedAnimateScrollToItem(unguarded))

        val guarded = """
            @Composable
            fun ExampleList(current: Int?) {
                val list = rememberLazyListState()
                val reducedMotion = LocalReducedMotion.current
                LaunchedEffect(current) {
                    if (current != null && !list.isScrollInProgress) {
                        if (reducedMotion) list.scrollToItem(current) else list.animateScrollToItem(current)
                    }
                }
            }
        """.trimIndent()
        assertFalse(hasUnguardedAnimateScrollToItem(guarded))

        val commentOnly = """
            @Composable
            fun ExampleList(current: Int?) {
                val list = rememberLazyListState()
                // Previously called list.animateScrollToItem(current)
                /* list.animateScrollToItem(current) */
                LaunchedEffect(current) {
                    if (current != null) list.scrollToItem(current)
                }
            }
        """.trimIndent()
        assertFalse(hasUnguardedAnimateScrollToItem(commentOnly))
    }
}
