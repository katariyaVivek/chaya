package com.chaya.app.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Holds every ModalBottomSheet and PlayerSheet surface to the heading landmark rule:
 * each sheet file must declare a heading via SheetHeading, Heading, headingSemantics(), heading(),
 * or PlayerSheet's heading parameter so TalkBack users can jump straight to the sheet title.
 */
class SheetHeadingSourceTest {

    private val modalSheetCall = Regex("""\bModalBottomSheet\s*\(""")
    private val playerSheetCall = Regex("""\bPlayerSheet\s*\(""")
    private val headingDeclaration = Regex(
        """\b(?:heading\s*\(\)|headingSemantics\s*\(\)|SheetHeading\s*\(|Heading\s*\(|heading\s*=)"""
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

    internal fun hasSheetWithoutHeading(fileName: String, source: String): Boolean {
        // PlayerSheet.kt is the reusable wrapper itself, not a leaf sheet surface.
        if (fileName == "PlayerSheet.kt") return false
        val cleaned = stripComments(source)
        val definesSheet = modalSheetCall.containsMatchIn(cleaned) || playerSheetCall.containsMatchIn(cleaned)
        return definesSheet && !headingDeclaration.containsMatchIn(cleaned)
    }

    @Test
    fun `every ModalBottomSheet and PlayerSheet file declares a heading landmark`() {
        val violations = mutableListOf<String>()
        var sheetFilesChecked = 0
        for (file in sources()) {
            val text = file.readText()
            val cleaned = stripComments(text)
            if (file.name != "PlayerSheet.kt" &&
                (modalSheetCall.containsMatchIn(cleaned) || playerSheetCall.containsMatchIn(cleaned))
            ) {
                sheetFilesChecked++
                if (hasSheetWithoutHeading(file.name, text)) {
                    violations += file.path
                }
            }
        }
        assertTrue("Expected at least 9 ModalBottomSheet/PlayerSheet files, checked $sheetFilesChecked", sheetFilesChecked >= 9)
        assertTrue(
            "Bottom sheet files missing a heading landmark (use SheetHeading, Heading, headingSemantics(), or PlayerSheet(heading = ...)): $violations",
            violations.isEmpty(),
        )
    }

    @Test
    fun `guard catches a ModalBottomSheet file that omits a heading declaration`() {
        val missingHeading = """
            @Composable
            fun ExampleSheet(onDismiss: () -> Unit) {
                ModalBottomSheet(onDismissRequest = onDismiss) {
                    Text("Title without heading semantics")
                }
            }
        """.trimIndent()
        assertTrue(hasSheetWithoutHeading("ExampleSheet.kt", missingHeading))

        val withSheetHeading = """
            @Composable
            fun ExampleSheet(onDismiss: () -> Unit) {
                ModalBottomSheet(onDismissRequest = onDismiss) {
                    SheetHeading("Title with heading semantics")
                }
            }
        """.trimIndent()
        assertFalse(hasSheetWithoutHeading("ExampleSheet.kt", withSheetHeading))

        val withPlayerSheetHeading = """
            @Composable
            fun ExamplePlayerSheet(onDismiss: () -> Unit) {
                PlayerSheet(onDismiss = onDismiss, heading = "EXAMPLE") {
                    Text("Body")
                }
            }
        """.trimIndent()
        assertFalse(hasSheetWithoutHeading("ExamplePlayerSheet.kt", withPlayerSheetHeading))
    }
}
