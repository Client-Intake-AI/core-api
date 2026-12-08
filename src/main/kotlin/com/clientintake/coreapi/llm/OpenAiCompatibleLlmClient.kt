package com.clientintake.coreapi.llm

import io.micronaut.context.annotation.Value
import io.micronaut.http.HttpRequest
import io.micronaut.http.MediaType
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.http.client.exceptions.HttpClientException
import io.micronaut.http.client.exceptions.HttpClientResponseException
import io.micronaut.http.client.exceptions.ReadTimeoutException
import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

/**
 * [LlmClient] over `POST {baseUrl}/chat/completions`. The HTTP client is the `llm` service client: its URL defaults to
 * `LLM_BASE_URL` and its read timeout is `LLM_TIMEOUT`.
 *
 * Logs one line per call with the model, the serving provider, the provider's generation ID, token counts, cost (when
 * returned), and latency. Never the messages, the output, or provider error bodies.
 */
@Singleton
class OpenAiCompatibleLlmClient(
    private val settings: LlmSettings,
    @param:Client(id = "llm") private val httpClient: HttpClient,
    @Value("\${micronaut.http.services.llm.url}") serverUrl: String,
    private val jsonMapper: JsonMapper,
) : LlmClient {
    private val log = LoggerFactory.getLogger(OpenAiCompatibleLlmClient::class.java)

    // Absolute: a relative "chat/completions" resolves against the URL like a link would, dropping its last segment
    // ("/api/v1" → "/api/chat/completions").
    private val endpoint = serverUrl.trim().trimEnd('/') + "/chat/completions"

    override fun complete(request: LlmRequest): LlmCompletion {
        val started = System.nanoTime()
        val body =
            try {
                httpClient.toBlocking().retrieve(httpRequest(request), String::class.java)
            } catch (e: Exception) {
                val error = errorFor(e)
                log
                    .atWarn()
                    .addKeyValue("model", settings.model)
                    .addKeyValue("error", error.code)
                    .addKeyValue("status", (e as? HttpClientResponseException)?.code())
                    .addKeyValue("exception", e.javaClass.name)
                    .addKeyValue("latencyMs", elapsedMs(started))
                    .log("llm call failed")
                throw LlmException(error)
            }
        return parse(body, started)
    }

    /** The request body: the common Chat Completions fields, plus OpenRouter's provider routing when it's OpenRouter. */
    internal fun requestBody(request: LlmRequest): Map<String, Any?> =
        buildMap {
            put("model", settings.model)
            put("messages", request.messages.map { mapOf("role" to it.role.wireName, "content" to it.content) })
            put("max_tokens", settings.maxTokens)
            if (settings.structuredOutput && request.responseSchema != null) {
                val schema = request.responseSchema
                put(
                    "response_format",
                    mapOf(
                        "type" to "json_schema",
                        "json_schema" to mapOf("name" to schema.name, "strict" to true, "schema" to schema.schema),
                    ),
                )
            }
            settings.reasoningEffort?.let { effort ->
                // OpenRouter's unified `reasoning` object; elsewhere the OpenAI field. Reasoning text isn't needed back.
                if (settings.isOpenRouter) {
                    put(
                        "reasoning",
                        mapOf("effort" to effort, "exclude" to true),
                    )
                } else {
                    put("reasoning_effort", effort)
                }
            }
            if (settings.isOpenRouter) providerRouting()?.let { put("provider", it) }
        }

    /** OpenRouter's `provider` object: pinned providers without fallbacks, and zero data retention. */
    private fun providerRouting(): Map<String, Any?>? {
        val routing =
            buildMap {
                if (settings.providers.isNotEmpty()) {
                    put("only", settings.providers)
                    put("allow_fallbacks", false)
                }
                if (settings.requireZdr) {
                    put("zdr", true)
                    put("data_collection", "deny")
                }
            }
        return routing.ifEmpty { null }
    }

    private fun httpRequest(request: LlmRequest): HttpRequest<String> {
        val http =
            HttpRequest
                .POST(endpoint, jsonMapper.writeValueAsString(requestBody(request)))
                .contentType(MediaType.APPLICATION_JSON_TYPE)
                .accept(MediaType.APPLICATION_JSON_TYPE)
        settings.apiKey?.let { http.bearerAuth(it) }
        return http
    }

    private fun parse(
        body: String?,
        started: Long,
    ): LlmCompletion {
        val root =
            try {
                body?.let { jsonMapper.readValue(it, JsonNode::class.java) }
            } catch (_: Exception) {
                null
            }
        // OpenRouter can answer 200 with an `error` object and no choices.
        val choice = root?.get("choices")?.takeIf { it.isArray && it.size() > 0 }?.get(0)
        val usage = root?.get("usage")
        val model = root?.textOrNull("model") ?: settings.model
        val provider = root?.textOrNull("provider")
        log
            .atInfo()
            .addKeyValue("model", model)
            .addKeyValue("provider", provider)
            .addKeyValue("generationId", root?.textOrNull("id"))
            .addKeyValue("promptTokens", usage?.numberOrNull("prompt_tokens"))
            .addKeyValue("completionTokens", usage?.numberOrNull("completion_tokens"))
            .addKeyValue("cost", usage?.numberOrNull("cost"))
            .addKeyValue("latencyMs", elapsedMs(started))
            .addKeyValue("error", if (choice == null) LlmError.PROVIDER_ERROR.code else null)
            .log("llm call")
        if (choice == null) throw LlmException(LlmError.PROVIDER_ERROR)
        return LlmCompletion(
            content = choice.get("message")?.textOrNull("content") ?: "",
            model = model,
            provider = provider,
            truncated = choice.textOrNull("finish_reason") == "length",
            usage =
                usage?.let {
                    LlmUsage(
                        promptTokens = it.numberOrNull("prompt_tokens")?.toLong(),
                        completionTokens = it.numberOrNull("completion_tokens")?.toLong(),
                        cost = it.numberOrNull("cost")?.toDouble(),
                    )
                },
            generationId = root?.textOrNull("id"),
        )
    }

    private fun errorFor(e: Exception): LlmError =
        when (e) {
            is ReadTimeoutException -> LlmError.TIMEOUT
            is HttpClientResponseException ->
                when (e.code()) {
                    429 -> LlmError.RATE_LIMITED
                    408, 504 -> LlmError.TIMEOUT
                    else -> LlmError.PROVIDER_ERROR
                }
            is HttpClientException -> LlmError.PROVIDER_ERROR
            else -> throw e
        }
}

private fun JsonNode.textOrNull(field: String): String? = get(field)?.takeIf { it.isString }?.stringValue?.takeIf { it.isNotBlank() }

private fun JsonNode.numberOrNull(field: String): Number? = get(field)?.takeIf { it.isNumber }?.numberValue

private fun elapsedMs(started: Long) = (System.nanoTime() - started) / 1_000_000
