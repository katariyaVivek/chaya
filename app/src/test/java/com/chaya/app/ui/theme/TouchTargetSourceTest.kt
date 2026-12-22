package com.chaya.app.ui.theme

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Holds the sources to PRODUCT.md's 48dp minimum touch target rule for Material interactive controls.
 * Fails if an IconButton, FilledTonalIconButton, or Slider receives a .size() or .height() under 48.dp.
 */
class TouchTargetSourceTest {

    private val minTargetDp = 48.0
    private val controlCall = Regex("""\b(FilledTonalIconButton|IconButton|Slider)\s*\(""")
    private val textCall = Regex("""\bText\s*\(""")
    private val rowCall = Regex("""\bRow\s*\(""")
    private val clickableModifier = Regex("""\.clickable\b""")
    private val interactiveModifier = Regex("""\.(?:clickable|combinedClickable|selectable|toggleable)\b""")
    private val sizeOrHeight = Regex("""\.(?:size|height)\(\s*(\d+(?:\.\d+)?)\.dp\s*\)""")
    private val minTargetSized = Regex("""\bMinTouchTarget\b|\bdefaultMinSize\s*\(""")
    private val modifierRef = Regex("""\bmodifier\s*=\s*([a-zA-Z_][a-zA-Z0-9_]*)\b""")
    private val thenModifierRef = Regex("""\.then\(\s*([a-zA-Z_][a-zA-Z0-9_]*)\s*\)""")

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

    private fun extractCallArgs(text: String, openParenIndex: Int): String {
        var depth = 0
        var i = openParenIndex
        while (i < text.length) {
            when (text[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return text.substring(openParenIndex + 1, i)
                }
            }
            i++
        }
        return text.substring(openParenIndex + 1)
    }

    private fun lineOf(text: String, offset: Int): Int =
        text.substring(0, offset).count { it == '\n' } + 1

    @Test
    fun `IconButton, FilledTonalIconButton, and Slider never shrink below 48dp`() {
        val violations = mutableListOf<String>()
        for (file in sources()) {
            val cleaned = stripComments(file.readText())
            for (match in controlCall.findAll(cleaned)) {
                val control = match.groupValues[1]
                val openParen = match.range.last
                val args = extractCallArgs(cleaned, openParen)
                val line = lineOf(cleaned, match.range.first)

                for (bad in sizeOrHeight.findAll(args)) {
                    val value = bad.groupValues[1].toDouble()
                    if (value < minTargetDp) {
                        violations += "${file.path}:$line ($control has ${bad.value})"
                    }
                }

                // Also catch local modifier variables passed to the control (e.g. val seekBar = modifier.height(28.dp)).
                for (ref in modifierRef.findAll(args)) {
                    val varName = ref.groupValues[1]
                    if (varName == "Modifier" || varName == "modifier") continue
                    val decl = Regex("""\bval\s+$varName\s*=\s*([^\n]+)""").find(cleaned)
                    val rhs = decl?.groupValues?.get(1) ?: continue
                    for (bad in sizeOrHeight.findAll(rhs)) {
                        val value = bad.groupValues[1].toDouble()
                        if (value < minTargetDp) {
                            violations += "${file.path}:$line ($control via $varName has ${bad.value})"
                        }
                    }
                }
            }
        }
        assertTrue(
            "Interactive controls shrunk below ${minTargetDp}dp (use TouchTargetCircleButton or default 48dp target): $violations",
            violations.isEmpty(),
        )
    }

    private fun hasMinimumTargetSizing(modifierExpr: String): Boolean {
        if (minTargetSized.containsMatchIn(modifierExpr)) return true
        return sizeOrHeight.findAll(modifierExpr).any { it.groupValues[1].toDouble() >= minTargetDp }
    }

    @Test
    fun `clickable Text composables declare a minimum 48dp touch target`() {
        val violations = mutableListOf<String>()
        for (file in sources()) {
            val cleaned = stripComments(file.readText())
            for (match in textCall.findAll(cleaned)) {
                val openParen = match.range.last
                val args = extractCallArgs(cleaned, openParen)
                val line = lineOf(cleaned, match.range.first)

                if (clickableModifier.containsMatchIn(args) && !hasMinimumTargetSizing(args)) {
                    violations += "${file.path}:$line (Text with raw .clickable lacks 48dp minimum target sizing)"
                }

                for (ref in modifierRef.findAll(args)) {
                    val varName = ref.groupValues[1]
                    if (varName == "Modifier" || varName == "modifier") continue
                    val decl = Regex("""\bval\s+$varName\s*=\s*([^\n]+)""").find(cleaned)
                    val rhs = decl?.groupValues?.get(1) ?: continue
                    if (clickableModifier.containsMatchIn(rhs) && !hasMinimumTargetSizing(rhs)) {
                        violations += "${file.path}:$line (Text via $varName with raw .clickable lacks 48dp minimum target sizing)"
                    }
                }
            }
        }
        assertTrue(
            "Clickable Text composables must use TouchTargetBox, TextButton, or explicit 48dp minimum sizing: $violations",
            violations.isEmpty(),
        )
    }

    /** Extracts a local `val <name> = ...` initializer before [beforeOffset], spanning balanced braces/parens. */
    private fun findLocalModifierInitializer(text: String, varName: String, beforeOffset: Int): String? {
        val decl = Regex("""\bval\s+$varName\s*(?::[^=]+)?=\s*""")
            .findAll(text.substring(0, beforeOffset))
            .lastOrNull() ?: return null
        val start = decl.range.last + 1
        var i = start
        var braceDepth = 0
        var parenDepth = 0
        var seenBlock = false
        while (i < beforeOffset) {
            when (text[i]) {
                '{' -> {
                    braceDepth++
                    seenBlock = true
                }
                '}' -> if (braceDepth > 0) braceDepth--
                '(' -> parenDepth++
                ')' -> if (parenDepth > 0) parenDepth--
                '\n' -> if (braceDepth == 0 && parenDepth == 0) {
                    val rest = text.substring(i + 1, beforeOffset).trimStart()
                    val continues = rest.startsWith(".") || rest.startsWith("else") || rest.startsWith("?:")
                    if (!continues && (seenBlock || i > start)) {
                        return text.substring(start, i)
                    }
                }
            }
            i++
        }
        return text.substring(start, beforeOffset)
    }

    @Test
    fun `interactive Row composables declare a minimum 48dp touch target`() {
        val violations = mutableListOf<String>()
        for (file in sources()) {
            val cleaned = stripComments(file.readText())
            for (match in rowCall.findAll(cleaned)) {
                val openParen = match.range.last
                val args = extractCallArgs(cleaned, openParen)
                val line = lineOf(cleaned, match.range.first)

                val referencedVars = buildSet {
                    for (ref in modifierRef.findAll(args)) add(ref.groupValues[1])
                    for (ref in thenModifierRef.findAll(args)) add(ref.groupValues[1])
                }.filterNot { it == "Modifier" || it == "modifier" }

                val resolvedInits = referencedVars.mapNotNull { varName ->
                    findLocalModifierInitializer(cleaned, varName, match.range.first)?.let { varName to it }
                }

                val hasDirectInteraction = interactiveModifier.containsMatchIn(args)
                val interactiveVar = resolvedInits.firstOrNull { (_, rhs) ->
                    interactiveModifier.containsMatchIn(rhs)
                }

                if (!hasDirectInteraction && interactiveVar == null) continue

                val hasMinSizing = hasMinimumTargetSizing(args) ||
                    resolvedInits.any { (_, rhs) -> hasMinimumTargetSizing(rhs) }

                if (!hasMinSizing) {
                    val via = interactiveVar?.first?.let { " via $it" } ?: ""
                    violations += "${file.path}:$line (interactive Row$via lacks 48dp minimum target sizing)"
                }
            }
        }
        assertTrue(
            "Interactive Row composables must declare defaultMinSize(minHeight = MinTouchTarget) or >= 48.dp height: $violations",
            violations.isEmpty(),
        )
    }
}
