package com.clientintake.coreapi.llm

import io.micronaut.context.ApplicationContext
import io.micronaut.context.exceptions.ConfigurationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class LlmSettingsTest {
    private val openRouter =
        LlmSettings(
            baseUrl = "https://openrouter.ai/api/v1",
            apiKey = "sk-or-SECRET",
            model = "vendor/model",
            maxTokens = 8000,
            structuredOutput = true,
            providers = listOf("SomeProvider"),
            requireZdr = true,
        )

    @ParameterizedTest
    @CsvSource(
        "https://openrouter.ai/api/v1, true",
        "https://OpenRouter.ai/api/v1, true",
        "https://eu.openrouter.ai/api/v1, true",
        "http://localhost:8000/v1, false",
        "https://notopenrouter.ai/v1, false",
        "https://openrouter.ai.example.com/v1, false",
    )
    fun `openrouter is recognised by host only`(
        baseUrl: String,
        expected: Boolean,
    ) {
        assertEquals(expected, openRouter.copy(baseUrl = baseUrl).isOpenRouter)
    }

    @Test
    fun `the api key is not in toString`() {
        assertFalse(openRouter.toString().contains("SECRET"))
    }

    @Test
    fun `pinned openrouter with zdr and a model has no problems`() {
        assertEquals(emptyList<String>(), llmSettingsProblems(openRouter))
    }

    @Test
    fun `openrouter needs zdr, a pinned provider, and a model`() {
        assertEquals(
            listOf(
                "LLM_MODEL is not set",
                "LLM_REQUIRE_ZDR must be true with OpenRouter",
                "LLM_PROVIDERS must pin at least one provider with OpenRouter",
            ),
            llmSettingsProblems(openRouter.copy(model = "", requireZdr = false, providers = emptyList())),
        )
    }

    @Test
    fun `a self-hosted server needs only a model`() {
        val vllm = openRouter.copy(baseUrl = "http://vllm:8000/v1", apiKey = null, providers = emptyList(), requireZdr = false)

        assertEquals(emptyList<String>(), llmSettingsProblems(vllm))
    }

    @Test
    fun `the service refuses to start outside dev and test when openrouter does not require zdr`() {
        val error =
            assertThrows<Exception> {
                start("worker", "llm.model" to "vendor/model", "llm.providers" to "SomeProvider", "llm.require-zdr" to "false")
            }

        assertEquals(
            "Invalid LLM configuration: LLM_REQUIRE_ZDR must be true with OpenRouter",
            generateSequence<Throwable>(error) { it.cause }.filterIsInstance<ConfigurationException>().first().message,
        )
    }

    @Test
    fun `the service refuses to start outside dev and test when openrouter has no pinned provider`() {
        val error = assertThrows<Exception> { start("worker", "llm.model" to "vendor/model") }

        assertTrue(
            generateSequence<Throwable>(error) { it.cause }
                .filterIsInstance<ConfigurationException>()
                .first()
                .message!!
                .contains("LLM_PROVIDERS"),
        )
    }

    @Test
    fun `the service starts outside dev and test with pinned zdr openrouter, and reads every setting from config`() {
        start(
            "worker",
            "llm.model" to " vendor/model ",
            "llm.providers" to "ProviderA, ProviderB",
            "llm.api-key" to "sk-or-SECRET",
            "llm.max-tokens" to "12000",
            "llm.structured-output" to "false",
        ).use {
            assertEquals(
                LlmSettings(
                    baseUrl = "https://openrouter.ai/api/v1",
                    apiKey = "sk-or-SECRET",
                    model = "vendor/model",
                    maxTokens = 12000,
                    structuredOutput = false,
                    providers = listOf("ProviderA", "ProviderB"),
                    requireZdr = true,
                ),
                it.getBean(LlmSettings::class.java),
            )
        }
    }

    @Test
    fun `dev may use openrouter without zdr or a pinned provider`() {
        // The worker environment keeps Firebase out of the context; dev is what matters here.
        start("worker,dev", "llm.require-zdr" to "false").use {
            assertFalse(it.getBean(LlmSettings::class.java).requireZdr)
        }
    }

    /** [environments] is comma-separated. */
    private fun start(
        environments: String,
        vararg properties: Pair<String, String>,
    ): ApplicationContext =
        ApplicationContext
            .builder()
            .environments(*environments.split(',').toTypedArray())
            .deduceEnvironment(false)
            .properties(
                mapOf(
                    "datasources.default.url" to "jdbc:postgresql://127.0.0.1:1/none",
                    "datasources.default.username" to "none",
                    "datasources.default.password" to "none",
                ) + properties,
            ).start()
}
