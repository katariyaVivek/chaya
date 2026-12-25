package com.chaya.app.ai

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Unit tests for [AiModel] JSON parsing and endpoint helpers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AiModelTest {

    @Test
    fun `AiSettings fromJson treats JSON null fields as absent`() {
        val withNullAddress = AiSettings.fromJson("""{"service": "openai", "address": null, "model": "gpt-4.1"}""")
        assertEquals("openai", withNullAddress.service)
        assertNull(withNullAddress.address)
        assertEquals("gpt-4.1", withNullAddress.model)
        assertEquals("https://api.openai.com/v1", withNullAddress.address())

        val allNull = AiSettings.fromJson("""{"service": null, "address": null, "model": null}""")
        assertEquals(AiSettings(), allNull)
    }

    @Test
    fun `failure treats JSON null error and message fields as absent`() {
        assertEquals(AiError.Status(500), failure(500, null, """{"error": {"message": null}}"""))
        assertEquals(AiError.Status(500), failure(500, null, """{"error": null, "message": null}"""))
        assertEquals(
            AiError.Said("Service overloaded"),
            failure(503, null, """{"error": {"message": null}, "message": "Service overloaded"}"""),
        )
    }

    @Test
    fun `openAiText ignores JSON null text parts`() {
        val answer = JSONObject(
            """{"choices": [{"message": {"content": [{"type": "text", "text": "hello"}, {"type": "image", "text": null}, {"type": "text", "text": " world"}]}}]}""",
        )
        assertEquals("hello world", openAiText(answer))
    }

    @Test
    fun `anthropicText ignores JSON null type and text fields`() {
        val answer = JSONObject(
            """{"content": [{"type": "text", "text": "hello"}, {"type": "text", "text": null}, {"type": null, "text": "skip"}, {"type": "text", "text": " world"}]}""",
        )
        assertEquals("hello world", anthropicText(answer))
    }

    @Test
    fun `chatModels ignores JSON null model ids`() {
        val listed = JSONObject(
            """{"data": [{"id": "gpt-4.1"}, {"id": null}, {"id": "models/gemini-2.5-flash"}]}""",
        )
        assertEquals(listOf("gemini-2.5-flash", "gpt-4.1"), chatModels(listed))
    }

    @Test
    fun `Endpoint of marks local network hosts and remote hosts accurately`() {
        val localAddresses = listOf(
            "http://127.0.0.1:11434/v1",
            "http://192.168.1.20:1234/v1",
            "http://localhost:8080/v1",
            "http://[fe80::1]:11434/v1",
        )
        for (address in localAddresses) {
            val endpoint = (Endpoint.of(AiSettings(service = "custom", address = address, model = "m"), null) as AiResult.Done).value
            assertTrue("$address should be marked local", endpoint.local)
        }
        val remote = (Endpoint.of(AiSettings(service = "openai", model = "gpt-4.1"), "sk-test") as AiResult.Done).value
        assertFalse("remote HTTPS endpoint should not be marked local", remote.local)
    }
}
