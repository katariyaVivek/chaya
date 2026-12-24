package com.chaya.app.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Holds every ModalBottomSheet, PlayerSheet, and ChayaSheet surface to the heading landmark rule:
 * each sheet file must declare a heading via SheetHeading, Heading, headingSemantics(), heading(),
 * PlayerSheet's heading parameter, or ChayaSheet's title parameter so TalkBack users can jump
 * straight to the sheet title.
 */
class SheetHeadingSourceTest {

    private val modalSheetCall = Regex("""\bModalBottomSheet\s*\(""")
    private val playerSheetCall = Regex("""\bPlayerSheet\s*\(""")
    private val chayaSheetCall = Regex("""\bChayaSheet\s*\(""")
    private val headingDeclaration = Regex(
        """\b(?:heading\s*\(\)|headingSemantics\s*\(\)|SheetHeading\s*\(|Heading\s*\(|heading\s*=|title\s*=)"""
    )
    private val wrapperFiles = setOf("PlayerSheet.kt", "ChayaSheet.kt")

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

    private fun definesSheet(cleaned: String): Boolean =
        modalSheetCall.containsMatchIn(cleaned) ||
            playerSheetCall.containsMatchIn(cleaned) ||
            chayaSheetCall.containsMatchIn(cleaned)

    internal fun hasSheetWithoutHeading(fileName: String, source: String): Boolean {
        // PlayerSheet.kt and ChayaSheet.kt are reusable wrappers, not leaf sheet surfaces.
        if (fileName in wrapperFiles) return false
        val cleaned = stripComments(source)
        return definesSheet(cleaned) && !headingDeclaration.containsMatchIn(cleaned)
    }

    @Test
    fun `every ModalBottomSheet, PlayerSheet, and ChayaSheet file declares a heading landmark`() {
        val violations = mutableListOf<String>()
        var sheetFilesChecked = 0
        for (file in sources()) {
            val text = file.readText()
            val cleaned = stripComments(text)
            if (file.name !in wrapperFiles && definesSheet(cleaned)) {
                sheetFilesChecked++
                if (hasSheetWithoutHeading(file.name, text)) {
                    violations += file.path
                }
            }
        }
        assertTrue("Expected at least 9 ModalBottomSheet/PlayerSheet/ChayaSheet files, checked $sheetFilesChecked", sheetFilesChecked >= 9)
        assertTrue(
            "Bottom sheet files missing a heading landmark (use SheetHeading, Heading, headingSemantics(), PlayerSheet(heading = ...), or ChayaSheet(title = ...)): $violations",
            violations.isEmpty(),
        )
    }

    @Test
    fun `guard catches a ModalBottomSheet or ChayaSheet file that omits a heading declaration`() {
        val missingHeading = """
            @Composable
            fun ExampleSheet(onDismiss: () -> Unit) {
                ModalBottomSheet(onDismissRequest = onDismiss) {
                    Text("Title without heading semantics")
                }
            }
        """.trimIndent()
        assertTrue(hasSheetWithoutHeading("ExampleSheet.kt", missingHeading))

        val missingChayaHeading = """
            @Composable
            fun ExampleChayaSheet(onDismiss: () -> Unit) {
                ChayaSheet(onDismiss = onDismiss) {
                    Text("Title without heading semantics")
                }
            }
        """.trimIndent()
        assertTrue(hasSheetWithoutHeading("ExampleChayaSheet.kt", missingChayaHeading))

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

        val withChayaSheetTitle = """
            @Composable
            fun ExampleChayaSheet(onDismiss: () -> Unit) {
                ChayaSheet(onDismiss = onDismiss, title = "Example") {
                    Text("Body")
                }
            }
        """.trimIndent()
        assertFalse(hasSheetWithoutHeading("ExampleChayaSheet.kt", withChayaSheetTitle))
    }
}
