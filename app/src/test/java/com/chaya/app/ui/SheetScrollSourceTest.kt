package com.chaya.app.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Holds every modal bottom sheet file to the scrollability invariant:
 * every file calling ModalBottomSheet directly must include a scroll container
 * (verticalScroll, LazyColumn, or LazyVerticalGrid) — or delegate to ChayaSheet / PlayerSheet,
 * both of which apply imePadding(), verticalScroll(rememberScrollState()), and navigationBarsPadding().
 */
class SheetScrollSourceTest {

    private val modalSheetCall = Regex("""\bModalBottomSheet\s*\(""")
    private val scrollContainer = Regex("""\b(?:verticalScroll\s*\(|LazyColumn\s*[({]|LazyVerticalGrid\s*[({])""")
    private val wrapperScrollModifiers = listOf(
        Regex("""\bimePadding\s*\(\)"""),
        Regex("""\bverticalScroll\s*\(\s*rememberScrollState\s*\(\)\s*\)"""),
        Regex("""\bnavigationBarsPadding\s*\(\)"""),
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

    internal fun hasModalSheetWithoutScroll(source: String): Boolean {
        val cleaned = stripComments(source)
        return modalSheetCall.containsMatchIn(cleaned) && !scrollContainer.containsMatchIn(cleaned)
    }

    @Test
    fun `every ModalBottomSheet file includes a scroll container`() {
        val violations = mutableListOf<String>()
        var modalSheetFilesChecked = 0
        for (file in sources()) {
            val text = file.readText()
            val cleaned = stripComments(text)
            if (modalSheetCall.containsMatchIn(cleaned)) {
                modalSheetFilesChecked++
                if (hasModalSheetWithoutScroll(text)) {
                    violations += file.path
                }
            }
        }
        assertTrue(
            "Expected at least 6 ModalBottomSheet files, checked $modalSheetFilesChecked",
            modalSheetFilesChecked >= 6,
        )
        assertTrue(
            "ModalBottomSheet files missing a scroll container (use ChayaSheet, PlayerSheet, verticalScroll, or LazyColumn): $violations",
            violations.isEmpty(),
        )
    }

    @Test
    fun `shared sheet wrappers apply imePadding, verticalScroll, and navigationBarsPadding`() {
        val wrappers = listOf(
            File("src/main/java/com/chaya/app/ui/components/ChayaSheet.kt"),
            File("src/main/java/com/chaya/app/ui/player/PlayerSheet.kt"),
        )
        for (wrapper in wrappers) {
            assertTrue("Expected wrapper file ${wrapper.path} to exist", wrapper.isFile)
            val cleaned = stripComments(wrapper.readText())
            for (modifier in wrapperScrollModifiers) {
                assertTrue(
                    "${wrapper.name} must apply ${modifier.pattern}",
                    modifier.containsMatchIn(cleaned),
                )
            }
        }
    }

    @Test
    fun `guard catches a ModalBottomSheet file that omits a scroll container`() {
        val nonScrollable = """
            @Composable
            fun ExampleSheet(onDismiss: () -> Unit) {
                ModalBottomSheet(onDismissRequest = onDismiss) {
                    Column {
                        SheetHeading("Static sheet")
                        Button(onClick = onDismiss) { Text("OK") }
                    }
                }
            }
        """.trimIndent()
        assertTrue(hasModalSheetWithoutScroll(nonScrollable))

        val withVerticalScroll = """
            @Composable
            fun ExampleSheet(onDismiss: () -> Unit) {
                ModalBottomSheet(onDismissRequest = onDismiss) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        SheetHeading("Scrollable sheet")
                    }
                }
            }
        """.trimIndent()
        assertFalse(hasModalSheetWithoutScroll(withVerticalScroll))

        val withLazyColumn = """
            @Composable
            fun ExampleSheet(onDismiss: () -> Unit) {
                ModalBottomSheet(onDismissRequest = onDismiss) {
                    LazyColumn {
                        item { SheetHeading("Lazy sheet") }
                    }
                }
            }
        """.trimIndent()
        assertFalse(hasModalSheetWithoutScroll(withLazyColumn))
    }
}
