package com.chaya.app.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Prevents Compose screens and sheets from using raw `.semantics { selected = ... }` on single-choice controls
 * instead of `Modifier.selectable(..., role = Role.RadioButton, ...)` (or the shared `RadioChoiceChip` /
 * `RadioChoiceSurface` primitives in `ui/components/Accessibility.kt`).
 *
 * Non-radio selection indicators (tabs with `Role.Tab`, multi-select grid tiles, and active playback rows) are
 * explicitly distinguished so genuine regressions on radio-choice controls fail immediately.
 */
class RadioSelectionSourceTest {

    private val semanticsCall = Regex("""\bsemantics\s*(?:\([^)]*\))?\s*\{""")
    private val selectedAssignment = Regex("""\b(?:this\.)?selected\s*=""")
    private val allowedRoleInBlock = Regex("""\brole\s*=\s*Role\.(?:RadioButton|Tab)\b""")

    /**
     * Non-radio surfaces that legitimately express active playback or multi-select state via `selected`:
     * - `LibraryGrid.kt`: multi-select long-press grid tile (`if (selected != null) this.selected = selected`)
     * - `ChapterViews.kt`: currently playing chapter row in a seek list
     * - `Transcript.kt`: currently playing / range-selected transcript line
     * - `TabGrid.kt`: active tab card in the tab switcher
     */
    private val nonRadioSelectionFiles = setOf(
        "LibraryGrid.kt",
        "ChapterViews.kt",
        "Transcript.kt",
        "TabGrid.kt",
    )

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

    private fun extractSemanticsBlocks(cleaned: String): List<String> {
        val blocks = mutableListOf<String>()
        for (match in semanticsCall.findAll(cleaned)) {
            val openBrace = match.range.last
            var depth = 0
            var end = openBrace
            while (end < cleaned.length) {
                when (cleaned[end]) {
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            blocks += cleaned.substring(openBrace + 1, end)
                            break
                        }
                    }
                }
                end++
            }
        }
        return blocks
    }

    internal fun hasRawSelectedSemantics(fileName: String, source: String): Boolean {
        if (fileName in nonRadioSelectionFiles) return false
        val cleaned = stripComments(source)
        return extractSemanticsBlocks(cleaned).any { block ->
            selectedAssignment.containsMatchIn(block) && !allowedRoleInBlock.containsMatchIn(block)
        }
    }

    @Test
    fun `no Compose source uses raw semantics selected without Role RadioButton or Role Tab`() {
        val violations = mutableListOf<String>()
        var filesChecked = 0
        for (file in sources()) {
            filesChecked++
            if (hasRawSelectedSemantics(file.name, file.readText())) {
                violations += file.path
            }
        }
        assertTrue("Expected to scan Android Kotlin sources, checked $filesChecked", filesChecked >= 20)
        assertTrue(
            "Files using raw `semantics { selected = ... }` without `Role.RadioButton` (use RadioChoiceChip, RadioChoiceSurface, or Modifier.selectable with Role.RadioButton): $violations",
            violations.isEmpty(),
        )
    }

    @Test
    fun `guard catches raw semantics selected and allows radio primitives and tabs`() {
        val rawChip = """
            @Composable
            fun ExampleChip(chosen: Boolean, onClick: () -> Unit) {
                Surface(
                    onClick = onClick,
                    modifier = Modifier.semantics { selected = chosen },
                ) {
                    Text("Option")
                }
            }
        """.trimIndent()
        assertTrue(hasRawSelectedSemantics("ExampleSheet.kt", rawChip))

        val rawContainer = """
            @Composable
            fun ExampleBar() {
                Row(modifier = Modifier.semantics { selected = true }) {
                    Text("Back")
                }
            }
        """.trimIndent()
        assertTrue(hasRawSelectedSemantics("ExampleBar.kt", rawContainer))

        val withRadioChoiceChip = """
            @Composable
            fun ExampleChip(chosen: Boolean, onClick: () -> Unit) {
                RadioChoiceChip(
                    label = "Option",
                    selected = chosen,
                    onClick = onClick,
                    containerColor = Color.Black,
                    contentColor = Color.White,
                )
            }
        """.trimIndent()
        assertFalse(hasRawSelectedSemantics("ExampleSheet.kt", withRadioChoiceChip))

        val withSelectableModifier = """
            @Composable
            fun ExampleRow(chosen: Boolean, onClick: () -> Unit) {
                Row(modifier = Modifier.selectable(selected = chosen, role = Role.RadioButton, onClick = onClick)) {
                    Text("Option")
                }
            }
        """.trimIndent()
        assertFalse(hasRawSelectedSemantics("ExampleSheet.kt", withSelectableModifier))

        val withTabRole = """
            @Composable
            fun ExampleTab(lit: Boolean) {
                Column(
                    modifier = Modifier.semantics(mergeDescendants = true) {
                        role = Role.Tab
                        selected = lit
                    },
                ) {
                    Text("Home")
                }
            }
        """.trimIndent()
        assertFalse(hasRawSelectedSemantics("ExampleBar.kt", withTabRole))
    }
}
