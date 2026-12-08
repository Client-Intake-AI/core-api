package com.clientintake.coreapi.evals

import com.clientintake.coreapi.drafting.DraftAnalysisValidator
import com.clientintake.coreapi.drafting.PROMPT_VERSION
import com.clientintake.coreapi.llm.LlmClient
import com.clientintake.coreapi.llm.LlmSettings
import com.clientintake.coreapi.llm.OpenAiCompatibleLlmClient
import com.clientintake.coreapi.support.FakeLlmServer
import io.micronaut.http.client.HttpClient
import io.micronaut.json.JsonMapper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path
import kotlin.io.path.exists

/** The runner against a mocked OpenAI-compatible server: saving, replaying, retries, and the budget. */
class EvalRunnerTest {
    @TempDir lateinit var dir: Path

    private val server = FakeLlmServer()
    private val http = HttpClient.create(URI(server.url).toURL())
    private val json = JsonMapper.createDefault()
    private val validator = DraftAnalysisValidator(json)
    private val fixture = loadFixtures(Path.of("evals/fixtures")).single { it.id == "mv-01-rear-end" }
    private val candidate = Candidate("vendor/model-a", "Model A", "vendor/model-a:free", true, "minimal", 4000, false, "", "")
    private val validOutput = json.writeValueAsString(EvalTestData.analysis())

    @AfterEach
    fun close() {
        http.close()
        server.close()
    }

    private fun liveClient(model: String): LlmClient =
        OpenAiCompatibleLlmClient(LlmSettings(server.url, null, model, 4000, true, emptyList(), false, "minimal"), http, server.url, json)

    private fun runner(
        live: Boolean,
        budget: Budget = Budget(1.0),
    ) = EvalRunner(ResponseStore(dir), budget, validator, { model, _ -> if (live) liveClient(model) else null }, emptyMap(), listOf(0L))

    @Test
    fun `a draft is generated, checked, assembled into Form 14A, and saved`() {
        server.complete(validOutput, model = "vendor/model-a-2026", provider = "ProviderB")

        val r = runner(live = true).runDraft(candidate, fixture, run = 1, useFree = false)

        assertTrue(r.firstTryValid && r.validAfterRetry)
        assertEquals(emptyList<InventedFact>(), r.checks!!.inventedFacts)
        assertTrue(r.form14a!!.contains("Ottilie Vandermeer"))
        assertEquals(listOf("ProviderB"), r.providers)
        assertEquals(0.0042, r.cost)
        assertTrue(ResponseStore(dir).path(PROMPT_VERSION, candidate.id, fixture.id, 1, 1).exists())
        assertEquals(
            "vendor/model-a",
            server.requests
                .single()
                .body
                .get("model")!!
                .stringValue,
        )
    }

    @Test
    fun `saved responses are re-scored without calling the model again`() {
        server.complete(validOutput)
        val first = runner(live = true).runDraft(candidate, fixture, 1, useFree = false)

        val replayed = runner(live = false).runDraft(candidate, fixture, 1, useFree = false)

        assertEquals(1, server.requests.size)
        assertTrue(replayed.validAfterRetry)
        assertEquals(first.form14a, replayed.form14a)
        assertEquals(first.cost, replayed.cost)
    }

    @Test
    fun `offline, a draft that was never saved is reported as not_saved`() {
        val r = runner(live = false).runDraft(candidate, fixture, 1, useFree = false)

        assertEquals("not_saved", r.error)
        assertFalse(r.validAfterRetry)
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun `an invalid first response is retried once, and counts against the first-try rate only`() {
        server.complete("not json").complete(validOutput)

        val r = runner(live = true).runDraft(candidate, fixture, 1, useFree = false)

        assertFalse(r.firstTryValid)
        assertTrue(r.validAfterRetry)
        assertEquals(2, r.attempts.size)
        assertEquals(2, server.requests.size)
    }

    @Test
    fun `free variants are requested when asked for, and saved under the candidate`() {
        server.complete(validOutput)

        val r = runner(live = true).runDraft(candidate, fixture, 1, useFree = true)

        assertEquals(
            "vendor/model-a:free",
            server.requests
                .single()
                .body
                .get("model")!!
                .stringValue,
        )
        assertTrue(r.usedFreeVariant)
        assertNotNull(ResponseStore(dir).read(ResponseStore(dir).path(PROMPT_VERSION, candidate.id, fixture.id, 1, 1)))
    }

    @Test
    fun `a provider error is retried, then reported as an error`() {
        server.respond(502, "{}").respond(502, "{}")

        val r = runner(live = true).runDraft(candidate, fixture, 1, useFree = false)

        assertEquals("provider_error", r.error)
        assertEquals(2, server.requests.size)
    }

    @Test
    fun `no call is made once spending has reached the limit`() {
        val budget = Budget(0.004)
        server.complete(validOutput)
        runner(live = true, budget).runDraft(candidate, fixture, 1, useFree = false)

        assertThrows<BudgetExceededException> { runner(live = true, budget).runDraft(candidate, fixture, 2, useFree = false) }
        assertEquals(1, server.requests.size)
        assertEquals(0.0042, budget.spent())
    }

    @Test
    fun `a response without usage gets its cost from OpenRouter's generation record`() {
        val body = server.completionBody(validOutput).replace(Regex(""","usage":\{[^}]*}"""), "")
        server.respond(200, body)
        val budget = Budget(1.0)
        val looked = mutableListOf<String>()
        val runner =
            EvalRunner(ResponseStore(dir), budget, validator, { m, _ -> liveClient(m) }, emptyMap(), listOf(0L), lookupCost = { id ->
                looked += id
                0.0123
            })

        val r = runner.runDraft(candidate, fixture, 1, useFree = false)

        assertEquals(listOf("gen-123"), looked)
        assertEquals(0.0123, r.cost)
        assertEquals(0.0123, budget.spent())
    }

    @Test
    fun `the eval sends the candidate's reasoning effort and no zero-retention routing`() {
        server.complete(validOutput)
        val openRouter =
            OpenAiCompatibleLlmClient(
                LlmSettings("https://openrouter.ai/api/v1", "k", "vendor/model-a", 4000, true, emptyList(), false, "minimal"),
                http,
                server.url,
                json,
            )
        EvalRunner(ResponseStore(dir), Budget(1.0), validator, { _, _ -> openRouter }, emptyMap()).runDraft(candidate, fixture, 1, false)

        val body = server.requests.single().body
        assertEquals("minimal", body.get("reasoning")!!.get("effort")!!.stringValue)
        assertEquals(null, body.get("provider"))
    }
}
