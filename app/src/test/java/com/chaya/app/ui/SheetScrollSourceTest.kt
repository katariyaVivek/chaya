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
    private val whenKeyword = Regex("""\bwhen\b""")
    private val composableFunHeader = Regex("""\bfun\s+([A-Z][A-Za-z0-9_]*)\s*\(""")
    private val helperCallPattern = Regex("""\b([A-Z][A-Za-z0-9_]*)\s*\(""")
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

    private fun findMatchingDelimiter(text: String, openIndex: Int, openChar: Char, closeChar: Char): Int {
        var depth = 0
        var i = openIndex
        while (i < text.length) {
            when (val ch = text[i]) {
                '"' -> {
                    if (text.startsWith("\"\"\"", i)) {
                        val end = text.indexOf("\"\"\"", i + 3)
                        i = if (end >= 0) end + 3 else text.length
                    } else {
                        i++
                        while (i < text.length) {
                            if (text[i] == '\\') i += 2
                            else if (text[i] == '"') {
                                i++
                                break
                            } else i++
                        }
                    }
                    continue
                }
                '\'' -> {
                    i++
                    while (i < text.length) {
                        if (text[i] == '\\') i += 2
                        else if (text[i] == '\'') {
                            i++
                            break
                        } else i++
                    }
                    continue
                }
                openChar -> depth++
                closeChar -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return -1
    }

    private fun extractModalSheetBodies(cleaned: String): List<String> {
        val bodies = mutableListOf<String>()
        for (match in modalSheetCall.findAll(cleaned)) {
            val openParen = cleaned.indexOf('(', match.range.first)
            val closeParen = findMatchingDelimiter(cleaned, openParen, '(', ')')
            if (closeParen < 0) continue
            var cursor = closeParen + 1
            while (cursor < cleaned.length && cleaned[cursor].isWhitespace()) cursor++
            if (cursor < cleaned.length && cleaned[cursor] == '{') {
                val closeBrace = findMatchingDelimiter(cleaned, cursor, '{', '}')
                if (closeBrace > cursor) {
                    bodies += cleaned.substring(cursor + 1, closeBrace)
                }
            }
        }
        return bodies
    }

    private fun extractComposableFunctionBodies(cleaned: String): Map<String, String> {
        val bodies = mutableMapOf<String, String>()
        for (match in composableFunHeader.findAll(cleaned)) {
            val name = match.groupValues[1]
            val openParen = cleaned.indexOf('(', match.range.first)
            val closeParen = findMatchingDelimiter(cleaned, openParen, '(', ')')
            if (closeParen < 0) continue
            var cursor = closeParen + 1
            while (cursor < cleaned.length && cleaned[cursor] != '{' && cleaned[cursor] != '=') cursor++
            if (cursor < cleaned.length && cleaned[cursor] == '{') {
                val closeBrace = findMatchingDelimiter(cleaned, cursor, '{', '}')
                if (closeBrace > cursor) {
                    bodies[name] = cleaned.substring(cursor + 1, closeBrace)
                }
            }
        }
        return bodies
    }

    private fun findOutermostWhenBlocks(body: String): List<IntRange> {
        val ranges = mutableListOf<IntRange>()
        var searchFrom = 0
        while (searchFrom < body.length) {
            val match = whenKeyword.find(body, searchFrom) ?: break
            var cursor = match.range.last + 1
            while (cursor < body.length && body[cursor].isWhitespace()) cursor++
            if (cursor < body.length && body[cursor] == '(') {
                val closeParen = findMatchingDelimiter(body, cursor, '(', ')')
                if (closeParen < 0) break
                cursor = closeParen + 1
                while (cursor < body.length && body[cursor].isWhitespace()) cursor++
            }
            if (cursor < body.length && body[cursor] == '{') {
                val closeBrace = findMatchingDelimiter(body, cursor, '{', '}')
                if (closeBrace > cursor) {
                    ranges += match.range.first..closeBrace
                    searchFrom = closeBrace + 1
                    continue
                }
            }
            searchFrom = match.range.last + 1
        }
        return ranges
    }

    private fun extractWhenBranches(whenBlock: String): List<Pair<String, String>> {
        val openBrace = whenBlock.indexOf('{')
        val closeBrace = whenBlock.lastIndexOf('}')
        if (openBrace < 0 || closeBrace <= openBrace) return emptyList()
        val inner = whenBlock.substring(openBrace + 1, closeBrace)
        val arrowPositions = mutableListOf<Int>()
        var braceDepth = 0
        var parenDepth = 0
        var i = 0
        while (i < inner.length) {
            when (inner[i]) {
                '"' -> {
                    if (inner.startsWith("\"\"\"", i)) {
                        val end = inner.indexOf("\"\"\"", i + 3)
                        i = if (end >= 0) end + 3 else inner.length
                    } else {
                        i++
                        while (i < inner.length) {
                            if (inner[i] == '\\') i += 2
                            else if (inner[i] == '"') {
                                i++
                                break
                            } else i++
                        }
                    }
                    continue
                }
                '{' -> braceDepth++
                '}' -> braceDepth--
                '(' -> parenDepth++
                ')' -> parenDepth--
                '-' -> if (braceDepth == 0 && parenDepth == 0 && i + 1 < inner.length && inner[i + 1] == '>') {
                    arrowPositions += i
                    i += 2
                    continue
                }
            }
            i++
        }
        if (arrowPositions.isEmpty()) return emptyList()

        val branchStarts = arrowPositions.mapIndexed { idx, arrowPos ->
            if (idx == 0) 0
            else {
                val lineStart = inner.lastIndexOf('\n', arrowPos).let { if (it < 0) 0 else it + 1 }
                lineStart
            }
        }
        return arrowPositions.mapIndexed { idx, arrowPos ->
            val labelStart = branchStarts[idx]
            val bodyStart = arrowPos + 2
            val bodyEnd = if (idx + 1 < branchStarts.size) branchStarts[idx + 1] else inner.length
            val label = inner.substring(labelStart, arrowPos).trim()
            val branchBody = inner.substring(bodyStart, bodyEnd).trim()
            label to branchBody
        }
    }

    internal fun modalSheetScrollViolations(source: String): List<String> {
        val cleaned = stripComments(source)
        val sheetBodies = extractModalSheetBodies(cleaned)
        if (sheetBodies.isEmpty()) return emptyList()
        val helpers = extractComposableFunctionBodies(cleaned)
        val violations = mutableListOf<String>()

        for ((sheetIndex, body) in sheetBodies.withIndex()) {
            val whenRanges = findOutermostWhenBlocks(body)
            val outsideWhen = buildString {
                var pos = 0
                for (range in whenRanges) {
                    append(body, pos, range.first)
                    pos = range.last + 1
                }
                append(body, pos, body.length)
            }
            if (scrollContainer.containsMatchIn(outsideWhen)) continue
            if (whenRanges.isEmpty()) {
                violations += "ModalBottomSheet#${sheetIndex + 1} has no scroll container"
                continue
            }
            for (range in whenRanges) {
                val branches = extractWhenBranches(body.substring(range))
                for ((label, branchBody) in branches) {
                    if (branchBody == "Unit" || branchBody == "return") continue
                    if (scrollContainer.containsMatchIn(branchBody)) continue
                    val delegatesToScrollableHelper = helperCallPattern.findAll(branchBody).any { call ->
                        val helperBody = helpers[call.groupValues[1]]
                        helperBody != null && scrollContainer.containsMatchIn(helperBody)
                    }
                    if (!delegatesToScrollableHelper) {
                        violations += "ModalBottomSheet#${sheetIndex + 1} branch '$label' has no scroll container"
                    }
                }
            }
        }
        return violations
    }

    internal fun hasModalSheetWithoutScroll(source: String): Boolean =
        modalSheetScrollViolations(source).isNotEmpty()

    @Test
    fun `every ModalBottomSheet file includes a scroll container`() {
        val violations = mutableListOf<String>()
        var modalSheetFilesChecked = 0
        for (file in sources()) {
            val text = file.readText()
            val cleaned = stripComments(text)
            if (modalSheetCall.containsMatchIn(cleaned)) {
                modalSheetFilesChecked++
                val fileViolations = modalSheetScrollViolations(text)
                if (fileViolations.isNotEmpty()) {
                    violations += "${file.path}: ${fileViolations.joinToString("; ")}"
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

    @Test
    fun `guard catches a two-branch ModalBottomSheet when one branch omits a scroll container`() {
        val inlineNonScrollableBranch = """
            @Composable
            fun TwoBranchSheet(loading: Boolean, onDismiss: () -> Unit) {
                ModalBottomSheet(onDismissRequest = onDismiss) {
                    Column {
                        SheetHeading("Two branches")
                        when (loading) {
                            true -> {
                                Column {
                                    Text("Loading")
                                }
                            }
                            false -> {
                                LazyColumn {
                                    item { Text("Ready") }
                                }
                            }
                        }
                    }
                }
            }
        """.trimIndent()
        assertTrue(hasModalSheetWithoutScroll(inlineNonScrollableBranch))
        assertTrue(
            "Expected violation for non-scrollable branch",
            modalSheetScrollViolations(inlineNonScrollableBranch).any { "true" in it },
        )

        val helperNonScrollableBranch = """
            @Composable
            fun HelperBranchSheet(state: Int, onDismiss: () -> Unit) {
                ModalBottomSheet(onDismissRequest = onDismiss) {
                    when (state) {
                        0 -> Unit
                        1 -> LoadingBranch()
                        else -> ReadyBranch()
                    }
                }
            }
            @Composable
            private fun LoadingBranch() {
                Column { Text("Loading") }
            }
            @Composable
            private fun ReadyBranch() {
                Column(Modifier.verticalScroll(rememberScrollState())) { Text("Ready") }
            }
        """.trimIndent()
        assertTrue(hasModalSheetWithoutScroll(helperNonScrollableBranch))
        assertTrue(
            "Expected violation for non-scrollable helper branch",
            modalSheetScrollViolations(helperNonScrollableBranch).any { "1" in it },
        )

        val allBranchesScrollable = """
            @Composable
            fun ScrollableTwoBranchSheet(state: Int, onDismiss: () -> Unit) {
                ModalBottomSheet(onDismissRequest = onDismiss) {
                    when (state) {
                        0 -> Unit
                        1 -> LoadingBranch()
                        else -> ReadyBranch()
                    }
                }
            }
            @Composable
            private fun LoadingBranch() {
                Column(Modifier.verticalScroll(rememberScrollState())) { Text("Loading") }
            }
            @Composable
            private fun ReadyBranch() {
                LazyColumn { item { Text("Ready") } }
            }
        """.trimIndent()
        assertFalse(hasModalSheetWithoutScroll(allBranchesScrollable))
    }
}
