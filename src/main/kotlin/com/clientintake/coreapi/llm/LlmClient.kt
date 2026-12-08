package com.clientintake.coreapi.llm

/**
 * A chat model behind the OpenAI-compatible Chat Completions API (PRI-11). The rest of the code uses this, never a
 * vendor SDK. Server-side only: the API key never reaches the browser.
 *
 * Messages and completions hold client data: never log them, and keep them out of `toString`.
 */
interface LlmClient {
    /**
     * One chat completion. Doesn't retry: a [LlmException] with [LlmError.TIMEOUT], [LlmError.RATE_LIMITED], or
     * [LlmError.PROVIDER_ERROR] is left to the caller (the job queue retries with backoff).
     */
    fun complete(request: LlmRequest): LlmCompletion
}

enum class LlmRole(
    val wireName: String,
) {
    SYSTEM("system"),
    USER("user"),
    ASSISTANT("assistant"),
}

class LlmMessage(
    val role: LlmRole,
    val content: String,
) {
    override fun toString() = "LlmMessage(role=$role, chars=${content.length})"
}

/** A JSON schema the response must match, sent as `response_format` when structured output is on. */
class LlmResponseSchema(
    /** Short identifier, e.g. `draft_analysis`. */
    val name: String,
    /** The JSON Schema document, as parsed JSON (maps, lists, scalars). */
    val schema: Map<String, Any?>,
)

class LlmRequest(
    val messages: List<LlmMessage>,
    val responseSchema: LlmResponseSchema? = null,
) {
    override fun toString() = "LlmRequest(messages=${messages.size}, responseSchema=${responseSchema?.name})"
}

class LlmCompletion(
    /** The model's text. Client data: never log it. */
    val content: String,
    /** The model that answered, as the server reports it (falls back to the requested model). */
    val model: String,
    /** The provider that served the request, when the server says (OpenRouter does). */
    val provider: String?,
    /** True when the output hit the token limit (`finish_reason` = `length`), so it is probably cut off. */
    val truncated: Boolean,
    /** Token counts and cost, when the server reports them (OpenRouter always does). */
    val usage: LlmUsage? = null,
    /** The server's ID for this generation (OpenRouter's links to its usage record). */
    val generationId: String? = null,
) {
    override fun toString() = "LlmCompletion(model=$model, provider=$provider, truncated=$truncated, chars=${content.length})"
}

/** What one call used. [cost] is in US dollars (OpenRouter credits); null when the server doesn't report it. */
data class LlmUsage(
    val promptTokens: Long?,
    val completionTokens: Long?,
    val cost: Double?,
)

/** The failure kinds callers handle; [code] is safe to log and to store (e.g. as a job error code). */
enum class LlmError(
    val code: String,
) {
    /** The output never matched the schema or broke a drafting rule (after the one retry). */
    INVALID_OUTPUT("invalid_output"),
    TIMEOUT("timeout"),
    PROVIDER_ERROR("provider_error"),
    RATE_LIMITED("rate_limited"),
}

/** Carries only the error code: never provider messages, prompts, or output, which can hold client data. */
class LlmException(
    val error: LlmError,
) : RuntimeException(error.code)
