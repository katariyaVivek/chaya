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
        val stringsXml = File("src/main/res/values/strings.xml").readText()
        assertTrue("Home has a Settings button", Regex("""HeaderButton\([^)]*"Settings"""").containsMatchIn(home))
        val hasLiteralRow = Regex("""SettingRow\([^)]*"AI model"""").containsMatchIn(settings)
        val hasResourceRow =
            Regex("""SettingRow\([\s\S]*?stringResource\(R\.string\.settings_ai_model\)""").containsMatchIn(settings) &&
                stringsXml.contains("""<string name="settings_ai_model">AI model</string>""")
        assertTrue("Settings has an AI model row", hasLiteralRow || hasResourceRow)
    }

    @Test
    fun `Settings is Chaya's one place of that name, reached from Home and the Library alike`() {
        val library = File("src/main/java/com/chaya/app/downloads/DownloadsScreen.kt").readText()
        val player = File("src/main/java/com/chaya/app/ui/player/PlayerScreen.kt").readText()
        assertTrue("the Library has a Settings button", Regex("""HeaderButton\([^)]*"Settings"""").containsMatchIn(library))
        // The player's speed, loop and lock are its own, named for what they are rather than for Chaya's Settings
        assertTrue("the player has a button called Settings", !Regex("""label = "Settings"""").containsMatchIn(player))
    }
}
