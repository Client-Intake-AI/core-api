package com.clientintake.coreapi.drafting

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clientintake.coreapi.drafting.DraftAnalysisFixtures.OUTPUT_MARKER
import com.clientintake.coreapi.drafting.DraftAnalysisFixtures.analysis
import com.clientintake.coreapi.drafting.DraftAnalysisFixtures.motorVehicleIntake
import com.clientintake.coreapi.drafting.DraftAnalysisFixtures.toJson
import com.clientintake.coreapi.intake.IntakePayloads
import com.clientintake.coreapi.llm.LlmError
import com.clientintake.coreapi.llm.LlmException
import com.clientintake.coreapi.support.FakeLlmServer
import io.micronaut.context.ApplicationContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory

/** `generateDraftAnalysis` end to end: prompt, real HTTP client, mocked OpenAI-compatible server, validation. */
class DraftAnalysisGeneratorTest {
    private val server = FakeLlmServer()
    private val context =
        ApplicationContext
            .builder()
            .environments("test")
            .deduceEnvironment(false)
            .properties(
                mapOf(
                    "llm.base-url" to "${server.url}/v1",
                    "llm.model" to "local/model",
                    "micronaut.http.services.llm.read-timeout" to "1s",
                ),
            ).start()
    private val generator = context.getBean(DraftAnalysisGenerator::class.java)

    private val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
    private val appender = ListAppender<ILoggingEvent>()

    @BeforeEach
    fun attach() {
        appender.start()
        root.addAppender(appender)
    }

    @AfterEach
    fun close() {
        root.detachAppender(appender)
        context.close()
        server.close()
    }

    private fun generate() = generator.generateDraftAnalysis(motorVehicleIntake(), NEGLIGENCE_TEMPLATE)

    private fun failure() = assertThrows<LlmException> { generate() }.error

    private val citingCase = toJson(analysis(materialFacts = listOf("As in Donoghue v Stevenson, a duty is owed.")))

    @Test
    fun `valid output is returned with the model, the serving provider, and the prompt and template versions`() {
        server.complete(toJson(analysis()), model = "local/model-2026", provider = "FakeProvider")

        val result = generate()

        assertEquals(2, result.analysis.materialFacts.size)
        assertEquals("local/model-2026", result.model)
        assertEquals("FakeProvider", result.provider)
        assertEquals(PROMPT_VERSION, result.promptVersion)
        assertEquals(NEGLIGENCE_TEMPLATE.version, result.templateVersion)
        assertEquals(1, server.requests.size)
    }

    @Test
    fun `invalid output then valid output succeeds on the one retry, with the errors fed back`() {
        server.complete("Here is your draft: {not json").complete(toJson(analysis()))

        generate()

        assertEquals(2, server.requests.size)
        val retry =
            server.requests[1]
                .body
                .get("messages")!!
                .values()
                .toList()
        assertEquals(listOf("system", "user", "assistant", "user"), retry.map { it.get("role")!!.stringValue })
        assertEquals("Here is your draft: {not json", retry[2].get("content")!!.stringValue)
        assertTrue(retry[3].get("content")!!.stringValue.contains("The response is not valid JSON."))
    }

    @Test
    fun `a schema mismatch twice fails as invalid_output after exactly one retry`() {
        val missingGaps = toJson(analysis().apply { remove("gaps") })
        server.complete(missingGaps).complete(missingGaps).complete(toJson(analysis()))

        assertEquals(LlmError.INVALID_OUTPUT, failure())
        assertEquals(2, server.requests.size)
    }

    @Test
    fun `output that cites a case is rejected`() {
        server.complete(citingCase).complete(citingCase)

        assertEquals(LlmError.INVALID_OUTPUT, failure())
    }

    @Test
    fun `output that names a statute outside the template is rejected`() {
        val otherStatute = toJson(analysis(limitationAssessment = "Within two years under the Limitations Act, 2002."))
        server.complete(otherStatute).complete(otherStatute)

        assertEquals(LlmError.INVALID_OUTPUT, failure())
    }

    @Test
    fun `a rejected citation is corrected on the retry`() {
        server.complete(citingCase).complete(toJson(analysis()))

        generate()

        val feedback =
            server.requests[1]
                .body
                .get("messages")!!
                .values()
                .last()
                .get("content")!!
                .stringValue
        assertTrue(feedback.contains("appears to cite a case"))
    }

    @Test
    fun `a timeout fails as timeout without a retry`() {
        server.respond(200, server.completionBody(toJson(analysis())), delayMs = 2_000)

        assertEquals(LlmError.TIMEOUT, failure())
        assertEquals(1, server.requests.size)
    }

    @Test
    fun `a 429 fails as rate_limited without a retry`() {
        server.respond(429, """{"error":{"message":"rate limited"}}""")

        assertEquals(LlmError.RATE_LIMITED, failure())
        assertEquals(1, server.requests.size)
    }

    @Test
    fun `a provider 5xx fails as provider_error without a retry`() {
        server.respond(503, """{"error":{"message":"overloaded"}}""")

        assertEquals(LlmError.PROVIDER_ERROR, failure())
        assertEquals(1, server.requests.size)
    }

    @Test
    fun `no prompt or response text reaches the logs`() {
        server
            .complete("$OUTPUT_MARKER {not json")
            .complete(toJson(analysis()))
            .respond(500, """{"error":{"message":"$OUTPUT_MARKER upstream echoed ${IntakePayloads.NARRATIVE}"}}""")
        generate()
        assertThrows<LlmException> { generate() }

        val events = appender.list.filter { it.loggerName.startsWith("com.clientintake") }
        assertEquals(5, events.size, "3 call lines (one failed) and 2 attempt lines")
        // Every logger, not just ours: the HTTP client must not log bodies either.
        val logged =
            appender.list.joinToString("\n") {
                "${it.formattedMessage} ${it.keyValuePairs.orEmpty()} ${it.mdcPropertyMap} ${it.throwableProxy?.message}"
            }
        listOf(OUTPUT_MARKER, IntakePayloads.CLIENT_NAME, "Quixote", "Northgate", "STANDARD TEMPLATE", "Rule 25.06").forEach {
            assertFalse(logged.contains(it), "Prompt or response text in logs: $it")
        }
        val call = events.first { it.formattedMessage == "llm call" }.keyValuePairs.associate { it.key to it.value }
        assertEquals("served-model", call["model"])
        assertEquals("FakeProvider", call["provider"])
        assertEquals("gen-123", call["generationId"])
        assertEquals(1200, call["promptTokens"])
        assertEquals(800, call["completionTokens"])
        assertEquals(0.0042, call["cost"])
    }
}
