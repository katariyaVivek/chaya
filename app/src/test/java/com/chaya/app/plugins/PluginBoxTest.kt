package com.chaya.app.plugins

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** What the box answers and hears. Its walls need a real WebView: `PluginBoxOnDeviceTest`. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PluginBoxTest {
    private val box = PluginBox(ApplicationProvider.getApplicationContext())
    private val run = PluginRun("1", JSONObject()) { ByteArray(0) }

    private fun answer() = JSONObject(run.await(0, 0))

    private fun status(url: String, method: String = "GET") = box.answerTo(method, url).statusCode

    @Test
    fun `the page is given its own files and nothing else`() {
        val own = box.answerTo("GET", "${PluginBox.ORIGIN}/box.html")
        assertEquals(200, own.statusCode)
        assertTrue(own.responseHeaders.getValue("Content-Security-Policy").startsWith("default-src 'none'"))
        PluginBox.FILES.keys.forEach { assertEquals(it, 200, status("${PluginBox.ORIGIN}/$it")) }
        listOf(
            "${PluginBox.ORIGIN}/", "${PluginBox.ORIGIN}/../databases/chaya.db", "${PluginBox.ORIGIN}/LICENSE", "${PluginBox.ORIGIN}/ask/",
            "${PluginBox.ORIGIN}/ask/1?%7B%7D", "https://example.org/", "http://192.168.1.1/", "file:///data/data/com.chaya.app/", "",
        ).forEach { assertEquals(it, 403, status(it)) }
        assertEquals(403, status("${PluginBox.ORIGIN}/box.html", method = "POST"))
    }

    @Test
    fun `a phone whose WebView is too old runs no plugin`() {
        val agent = "Mozilla/5.0 (Linux; Android 14; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/%s Mobile Safari/537.36"
        assertTrue(PluginBox.isNewEnough(agent.format("112.0.5615.47")))
        assertFalse(PluginBox.isNewEnough(agent.format("111.0.0.0")))
        assertFalse(PluginBox.isNewEnough("Something else"))
    }

    @Test
    fun `what a plugin tells is kept until it is over`() {
        run.hear("""{"started":true}""")
        run.hear("""{"row":{"name":"Moon"}}""")
        run.hear("""{"over":null}""")
        run.hear("""{"row":{"name":"Too late"}}""")
        val answer = answer()
        assertEquals("""[{"name":"Moon"}]""", answer.getJSONArray("rows").toString())
        assertTrue(answer.isNull("over"))
    }

    @Test
    fun `a plugin that does not end is late with what it told`() {
        run.hear("""{"started":true}""")
        run.hear("""{"row":{"name":"Moon"}}""")
        val answer = answer()
        assertEquals("late" to 1, answer.getString("over") to answer.getJSONArray("rows").length())
    }

    @Test
    fun `one that says nonsense, too much or too many rows is over`() {
        listOf("", "[]", "{", "\"" + "a".repeat(PluginRun.LONGEST_ROW) + "\"").forEach { said ->
            val run = PluginRun("1", JSONObject()) { ByteArray(0) }
            run.hear(said)
            assertEquals("It said what no plugin says", JSONObject(run.await(0, 0)).getString("over"))
        }
        val deep = "[".repeat(15_000) + "]".repeat(15_000)
        listOf("""{"row":{"name":$deep}}""", """{"row":$deep}""", """{"over":$deep}""", deep, """{"row":{"name":{"a":[1]}}}""",
            // Android's reader takes these for words and remarks too, so a quote in one hides nothing
            """{'"':$deep}""", "{#\"\n\"row\":$deep}", "{/*\"*/\"row\":$deep}", """{"row":{"name":'"',"b":$deep}}""").forEach { said ->
            val run = PluginRun("1", JSONObject()) { ByteArray(0) }
            run.hear(said)
            assertEquals(said.take(20), "It said what no plugin says", JSONObject(run.await(0, 0)).getString("over"))
        }
        // Brackets in what it found are only letters
        run.hear("""{"row":{"name":"[[[{{{ \"Moon\" [[["}}""")
        repeat(PluginRun.MOST_ROWS + 10) { run.hear("""{"row":{"name":"Moon $it"}}""") }
        val answer = answer()
        assertTrue(answer.isNull("over"))
        assertEquals(PluginRun.MOST_ROWS, answer.getJSONArray("rows").length())
    }

    @Test
    fun `the time to search begins when the plugin does`() {
        val waiting = thread { run.await(startMillis = 60_000, searchMillis = 10) }
        waiting.join(100)
        assertTrue(waiting.isAlive)
        run.hear("""{"started":true}""")
        waiting.join(TimeUnit.SECONDS.toMillis(10))
        assertFalse(waiting.isAlive)
        assertEquals("late", answer().getString("over"))
    }
}
