package com.chaya.app.settings

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Where the app tells people to go is a way that exists. Three messages and the player's subtitle card sent people to
 * "Library › ⋮ › AI model", but the Library has no menu of its own: its only ⋮ is each download's. Ways are written
 * once, in [Directions], and each of its steps is checked against the screen it names.
 */
class DirectionsTest {

    private val sources = File("src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    @Test
    fun `no message names a way except through Directions`() {
        assertTrue("No sources found from ${File(".").absolutePath}", sources.isNotEmpty())
        val literal = Regex("\"[^\"]*›[^\"]*\"")
        val found = sources.filter { it.name != "Directions.kt" }.flatMap { file ->
            file.readLines().withIndex()
                .filter { (_, line) -> !line.trimStart().startsWith("*") && !line.trimStart().startsWith("//") }
                .filter { (_, line) -> literal.containsMatchIn(line) }
                .map { (i, line) -> "${file.path}:${i + 1}: ${line.trim()}" }
        }
        assertTrue("A way written in a message, not taken from Directions: $found", found.isEmpty())
    }

    @Test
    fun `each step of the way to the AI model is something on the screen before it`() {
        assertTrue(Directions.AI_MODEL, Directions.AI_MODEL == "Home › Settings › AI model")
        val home = File("src/main/java/com/chaya/app/home/HomeScreen.kt").readText()
        val settings = File("src/main/java/com/chaya/app/settings/SettingsScreen.kt").readText()
        assertTrue("Home has a Settings button", Regex("""HeaderButton\([^)]*"Settings"""").containsMatchIn(home))
        assertTrue("Settings has an AI model row", Regex("""SettingRow\([^)]*"AI model"""").containsMatchIn(settings))
    }
}
