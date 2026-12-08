package com.clientintake.coreapi.llm

import io.micronaut.context.annotation.Context
import io.micronaut.context.annotation.Factory
import io.micronaut.context.annotation.Value
import io.micronaut.context.env.Environment
import io.micronaut.context.exceptions.ConfigurationException
import java.net.URI

/**
 * Which OpenAI-compatible server and model to call (PRI-11). All from config (`LLM_*` env vars): switching between
 * OpenRouter, vLLM, Ollama, or another host is a config change. The request timeout is the HTTP client's
 * (`micronaut.http.services.llm.read-timeout`, `LLM_TIMEOUT`).
 */
data class LlmSettings(
    /** E.g. `https://openrouter.ai/api/v1`; requests go to `{baseUrl}/chat/completions`. */
    val baseUrl: String,
    /** Sent as a bearer token when set. A self-hosted server may not need one. */
    val apiKey: String?,
    val model: String,
    val maxTokens: Int,
    /** Ask for JSON matching the output schema via `response_format`. Turn off for models that don't support it. */
    val structuredOutput: Boolean,
    /** OpenRouter only: the providers allowed to serve requests (pinned, no fallbacks). Empty: OpenRouter picks. */
    val providers: List<String>,
    /** OpenRouter only: route only to providers with zero data retention. Required outside dev and test. */
    val requireZdr: Boolean,
    /**
     * Reasoning effort (`none`, `minimal`, `low`, ...) for models that reason; null leaves the model's default. Run
     * production with the setting the model was evaluated with (PRI-15).
     */
    val reasoningEffort: String? = null,
) {
    /** OpenRouter-only request settings (provider routing) are sent only when this is true. */
    val isOpenRouter: Boolean
        get() = URI(baseUrl).host?.lowercase()?.let { it == "openrouter.ai" || it.endsWith(".openrouter.ai") } ?: false

    // The API key is a secret: keep it out of toString (and so out of logs and exception messages).
    override fun toString() =
        "LlmSettings(baseUrl=$baseUrl, model=$model, maxTokens=$maxTokens, structuredOutput=$structuredOutput, " +
            "providers=$providers, requireZdr=$requireZdr, reasoningEffort=$reasoningEffort)"
}

/**
 * Why [settings] can't be used outside the dev and test environments; empty when they can. With OpenRouter, each
 * request passes through OpenRouter and the hosting provider, so production requires zero data retention and a
 * pinned provider (LLD §10).
 */
fun llmSettingsProblems(settings: LlmSettings): List<String> =
    buildList {
        if (settings.model.isBlank()) add("LLM_MODEL is not set")
        if (settings.isOpenRouter && !settings.requireZdr) add("LLM_REQUIRE_ZDR must be true with OpenRouter")
        if (settings.isOpenRouter && settings.providers.isEmpty()) add("LLM_PROVIDERS must pin at least one provider with OpenRouter")
    }

@Factory
class LlmSettingsFactory {
    /** Eager, so the service refuses to start (rather than failing on the first draft) when misconfigured. */
    @Context
    fun llmSettings(
        @Value("\${llm.base-url}") baseUrl: String,
        @Value("\${llm.api-key:}") apiKey: String,
        @Value("\${llm.model:}") model: String,
        @Value("\${llm.max-tokens}") maxTokens: Int,
        @Value("\${llm.structured-output}") structuredOutput: Boolean,
        @Value("\${llm.providers:}") providers: String,
        @Value("\${llm.require-zdr}") requireZdr: Boolean,
        @Value("\${llm.reasoning-effort:}") reasoningEffort: String,
        environment: Environment,
    ): LlmSettings {
        val settings =
            LlmSettings(
                baseUrl = baseUrl.trim().trimEnd('/'),
                apiKey = apiKey.trim().ifEmpty { null },
                model = model.trim(),
                maxTokens = maxTokens,
                structuredOutput = structuredOutput,
                providers = providers.split(',').map { it.trim() }.filter { it.isNotEmpty() },
                requireZdr = requireZdr,
                reasoningEffort = reasoningEffort.trim().ifEmpty { null },
            )
        if (environment.activeNames.none { it == "dev" || it == "test" }) {
            val problems = llmSettingsProblems(settings)
            if (problems.isNotEmpty()) throw ConfigurationException("Invalid LLM configuration: ${problems.joinToString("; ")}")
        }
        return settings
    }
}
