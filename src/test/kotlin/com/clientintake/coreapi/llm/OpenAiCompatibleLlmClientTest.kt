package com.clientintake.coreapi.llm

import com.clientintake.coreapi.support.FakeLlmServer
import io.micronaut.context.ApplicationContext
import io.micronaut.json.tree.JsonNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Runs the real client, wired from config, against a mocked OpenAI-compatible server. */
class OpenAiCompatibleLlmClientTest {
    private val server = FakeLlmServer()
    private var context: ApplicationContext? = null

    private val request =
        LlmRequest(
            listOf(LlmMessage(LlmRole.SYSTEM, "system text"), LlmMessage(LlmRole.USER, "user text")),
            LlmResponseSchema("test_output", mapOf("type" to "object", "required" to listOf("a"))),
        )

    @AfterEach
    fun close() {
        context?.close()
        server.close()
    }

    /** OpenRouter as configured in production, with the `llm` HTTP client pointed at the mocked server. */
    private fun openRouterClient(vararg properties: Pair<String, Any>) =
        client(
            "llm.base-url" to "https://openrouter.ai/api/v1",
            "micronaut.http.services.llm.url" to "${server.url}/api/v1",
            "llm.api-key" to "sk-or-test-key",
            "llm.model" to "vendor/model-a",
            "llm.providers" to "ProviderA,ProviderB",
            *properties,
        )

    /** A self-hosted server (e.g. vLLM): only the base URL and model differ in config. */
    private fun vllmClient(vararg properties: Pair<String, Any>) =
        client("llm.base-url" to "${server.url}/v1", "llm.model" to "local/model-b", *properties)

    private fun client(vararg properties: Pair<String, Any>): LlmClient {
        val started =
            ApplicationContext
                .builder()
                .environments("test")
                .deduceEnvironment(false)
                .properties(mapOf<String, Any>("micronaut.http.services.llm.read-timeout" to "1s") + properties)
                .start()
        context = started
        return started.getBean(LlmClient::class.java)
    }

    private fun JsonNode.text(field: String) = get(field)?.stringValue

    @Test
    fun `openrouter requests carry the model, token limit, schema, and pinned zero-retention routing`() {
        server.complete("{}")

        openRouterClient().complete(request)

        val sent = server.requests.single()
        assertEquals("/api/v1/chat/completions", sent.path)
        assertEquals("Bearer sk-or-test-key", sent.authorization)
        val body = sent.body
        assertEquals("vendor/model-a", body.text("model"))
        assertEquals(8000, body.get("max_tokens")!!.intValue)
        assertEquals(
            listOf("system" to "system text", "user" to "user text"),
            body.get("messages")!!.values().map {
                it.text("role") to
                    it.text("content")
            },
        )
        val format = body.get("response_format")!!
        assertEquals("json_schema", format.text("type"))
        assertEquals("test_output", format.get("json_schema")!!.text("name"))
        assertTrue(format.get("json_schema")!!.get("strict")!!.booleanValue)
        assertEquals("object", format.get("json_schema")!!.get("schema")!!.text("type"))
        val provider = body.get("provider")!!
        assertEquals(listOf("ProviderA", "ProviderB"), provider.get("only")!!.values().map { it.stringValue })
        assertFalse(provider.get("allow_fallbacks")!!.booleanValue)
        assertTrue(provider.get("zdr")!!.booleanValue)
        assertEquals("deny", provider.text("data_collection"))
    }

    @Test
    fun `a plain openai-compatible server gets the same request without openrouter routing or an api key`() {
        server.complete("{}", provider = null)

        vllmClient().complete(request)

        val sent = server.requests.single()
        assertEquals("/v1/chat/completions", sent.path)
        assertNull(sent.authorization)
        assertEquals("local/model-b", sent.body.text("model"))
        assertEquals("json_schema", sent.body.get("response_format")!!.text("type"))
        assertNull(sent.body.get("provider"))
    }

    @Test
    fun `openrouter without pinned providers still requires zero data retention`() {
        server.complete("{}")

        openRouterClient("llm.providers" to "").complete(request)

        val provider =
            server.requests
                .single()
                .body
                .get("provider")!!
        assertNull(provider.get("only"))
        assertNull(provider.get("allow_fallbacks"))
        assertTrue(provider.get("zdr")!!.booleanValue)
    }

    @Test
    fun `structured output can be turned off for models that do not support it`() {
        server.complete("{}")

        vllmClient("llm.structured-output" to "false").complete(request)

        assertNull(
            server.requests
                .single()
                .body
                .get("response_format"),
        )
    }

    @Test
    fun `the completion carries the served model, the serving provider, and the content`() {
        server.complete("""{"a": 1}""", model = "vendor/model-a-2026", provider = "ProviderB")

        val completion = openRouterClient().complete(request)

        assertEquals("""{"a": 1}""", completion.content)
        assertEquals("vendor/model-a-2026", completion.model)
        assertEquals("ProviderB", completion.provider)
        assertFalse(completion.truncated)
    }

    @Test
    fun `the completion carries token counts, cost, and the generation id`() {
        server.complete("{}")

        val completion = openRouterClient().complete(request)

        assertEquals(LlmUsage(promptTokens = 1200, completionTokens = 800, cost = 0.0042), completion.usage)
        assertEquals("gen-123", completion.generationId)
    }

    @Test
    fun `no reasoning setting is sent unless one is configured`() {
        server.complete("{}").complete("{}")

        openRouterClient().complete(request)
        vllmClient().complete(request)

        server.requests.forEach {
            assertNull(it.body.get("reasoning"))
            assertNull(it.body.get("reasoning_effort"))
        }
    }

    @Test
    fun `reasoning effort goes in openrouter's reasoning object, without the reasoning text`() {
        server.complete("{}")

        openRouterClient("llm.reasoning-effort" to "minimal").complete(request)

        val reasoning =
            server.requests
                .single()
                .body
                .get("reasoning")!!
        assertEquals("minimal", reasoning.text("effort"))
        assertTrue(reasoning.get("exclude")!!.booleanValue)
    }

    @Test
    fun `reasoning effort goes in reasoning_effort on other servers`() {
        server.complete("{}", provider = null)

        vllmClient("llm.reasoning-effort" to "low").complete(request)

        val body = server.requests.single().body
        assertEquals("low", body.text("reasoning_effort"))
        assertNull(body.get("reasoning"))
    }

    @Test
    fun `output cut off at the token limit is marked truncated`() {
        server.complete("""{"a": """, finishReason = "length")

        assertTrue(vllmClient().complete(request).truncated)
    }

    @Test
    fun `429 is rate_limited`() {
        server.respond(429, """{"error":{"message":"slow down"}}""")

        assertEquals(LlmError.RATE_LIMITED, assertThrows<LlmException> { vllmClient().complete(request) }.error)
    }

    @Test
    fun `a provider 5xx is provider_error`() {
        server.respond(502, """{"error":{"message":"upstream failed"}}""")

        assertEquals(LlmError.PROVIDER_ERROR, assertThrows<LlmException> { vllmClient().complete(request) }.error)
    }

    @Test
    fun `a 200 without choices is provider_error`() {
        server.respond(200, """{"error":{"code":502,"message":"provider returned error"}}""")

        assertEquals(LlmError.PROVIDER_ERROR, assertThrows<LlmException> { vllmClient().complete(request) }.error)
    }

    @Test
    fun `a response slower than the timeout is timeout`() {
        server.respond(200, server.completionBody("{}"), delayMs = 2_000)

        assertEquals(LlmError.TIMEOUT, assertThrows<LlmException> { vllmClient().complete(request) }.error)
    }

    @Test
    fun `typed errors carry only their code`() {
        assertEquals("rate_limited", LlmException(LlmError.RATE_LIMITED).message)
    }
}
