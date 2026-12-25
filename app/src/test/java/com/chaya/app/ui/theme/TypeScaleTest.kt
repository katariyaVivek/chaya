package com.chaya.app.ui.theme

import androidx.compose.ui.text.TextStyle
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Holds the sources to DESIGN.md's sizes of text and of space. Eighty-seven places had set a text size of their own and
 * pages stood at fourteen different distances from the side: each looked right alone, and together they read as untidy.
 */
class TypeScaleTest {

    private val textSizes = setOf(28, 24, 20, 16, 14, 12)

    /** DESIGN.md › Space. Past 32 a distance is a place kept for something (the bar, a picture), not a gap. */
    private val spaces = setOf(0, 1, 2, 4, 8, 12, 16, 20, 24, 32)

    /** The bar's names are fitted to the slot they stand in, and its parts to one another. */
    private val fitted = setOf("ChayaBar.kt")

    /** A size, or a style made from nothing, which is in the phone's face and not Chaya's. */
    private val textSize = Regex("""\d\)?\.(?:sp|em)\b|\bTextStyle\(""")
    private val gap = Regex("""(?:PaddingValues|\.padding|spacedBy|Spacer)\(""")
    private val dp = Regex("""(?<![\w.])(\d+(?:\.\d+)?)\.dp""")

    private fun sources(): List<File> =
        File("src/main/java/com/chaya").walkTopDown().filter { it.isFile && it.extension == "kt" && it.name !in fitted }.toList()
            .also { assertTrue("No sources found from ${File(".").absolutePath}", it.isNotEmpty()) }

    @Test
    fun `the app has six sizes of text`() {
        val styles: List<TextStyle> = with(Typography) {
            listOf(
                displayLarge, displayMedium, displaySmall, headlineLarge, headlineMedium, headlineSmall, titleLarge, titleMedium,
                titleSmall, bodyLarge, bodyMedium, bodySmall, labelLarge, labelMedium, labelSmall,
            )
        }
        assertEquals(textSizes, styles.map { it.fontSize.value.toInt() }.toSet())
        assertTrue("Every style is in Chaya's own face", styles.all { it.fontFamily == Onest })
    }

    @Test
    fun `no screen sets a text size or a face of its own`() {
        val found = sources().filter { it.name != "Type.kt" }.flatMap { file ->
            file.readLines().withIndex().filter { (_, line) -> textSize.containsMatchIn(line) }.map { (i, _) -> "${file.name}:${i + 1}" }
        }
        assertTrue("Use a style from MaterialTheme.typography: $found", found.isEmpty())
    }

    @Test
    fun `every gap is on the scale`() {
        val found = sources().flatMap { file ->
            val text = file.readText()
            gap.findAll(text).flatMap { call ->
                val inside = text.substring(call.range.last, closing(text, call.range.last))
                dp.findAll(inside).map { it.groupValues[1].toDouble() }
                    .filter { it <= 32 && (it % 1 != 0.0 || it.toInt() !in spaces) }
                    .map { "${file.name}:${text.substring(0, call.range.first).count { c -> c == '\n' } + 1} ($it)" }
            }
        }
        assertTrue("Gaps off DESIGN.md's scale $spaces: $found", found.isEmpty())
    }

    private fun closing(text: String, open: Int): Int {
        var depth = 0
        for (i in open until text.length) {
            if (text[i] == '(') depth++
            if (text[i] == ')' && --depth == 0) return i
        }
        return text.length
    }
}
