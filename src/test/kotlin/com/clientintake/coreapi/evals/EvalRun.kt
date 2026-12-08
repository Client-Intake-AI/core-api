package com.clientintake.coreapi.evals

import com.clientintake.coreapi.drafting.DraftAnalysis
import com.clientintake.coreapi.drafting.DraftAnalysisCheck
import com.clientintake.coreapi.drafting.DraftAnalysisGenerator
import com.clientintake.coreapi.drafting.DraftAnalysisValidator
import com.clientintake.coreapi.drafting.Form14AInput
import com.clientintake.coreapi.drafting.PROMPT_VERSION
import com.clientintake.coreapi.drafting.buildDraftPrompt
import com.clientintake.coreapi.drafting.buildForm14A
import com.clientintake.coreapi.drafting.renderForm14AText
import com.clientintake.coreapi.llm.LlmClient
import com.clientintake.coreapi.llm.LlmError
import com.clientintake.coreapi.llm.LlmException
import com.clientintake.coreapi.llm.LlmUsage
import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode
import java.nio.file.Path
import kotlin.io.path.readText

/** A model to evaluate (`evals/models.json`). */
class Candidate(
    /** The OpenRouter model ID; also the key responses are saved under. */
    val id: String,
    val label: String,
    /** The `:free` variant, used instead of [id] when a run asks for free variants. */
    val freeId: String?,
    /** Send the output schema as `response_format` (LLM_STRUCTURED_OUTPUT). */
    val structuredOutput: Boolean,
    /** LLM_REASONING_EFFORT for this model: the lowest it accepts. Null: the model doesn't reason. */
    val reasoningEffort: String?,
    /** LLM_MAX_TOKENS for this model: enough for a full draft, plus reasoning where it can't be turned off. */
    val maxTokens: Int,
    /** Kept out of runs unless named with `--candidates` (e.g. the Claude reserve). */
    val reserve: Boolean,
    /** Whether and how it could be self-hosted. */
    val selfHosting: String,
    /** Where the serving providers process data, and anything else the report should say. */
    val notes: String,
)

fun loadCandidates(path: Path): List<Candidate> {
    val root = JsonMapper.createDefault().readValue(path.readText(), JsonNode::class.java)!!
    return root.get("candidates")!!.values().map { n ->
        fun str(field: String) = n.get(field)?.takeIf { it.isString }?.stringValue
        Candidate(
            id = str("id")!!,
            label = str("label") ?: str("id")!!,
            freeId = str("freeId"),
            structuredOutput = n.get("structuredOutput")?.booleanValue ?: true,
            reasoningEffort = str("reasoningEffort"),
            maxTokens = n.get("maxTokens")?.intValue ?: 4000,
            reserve = n.get("reserve")?.booleanValue ?: false,
            selfHosting = str("selfHosting") ?: "",
            notes = str("notes") ?: "",
        )
    }
}

/** US dollars per token, from OpenRouter's `/models`. */
data class Price(
    val prompt: Double,
    val completion: Double,
) {
    fun cost(usage: LlmUsage?) = (usage?.promptTokens ?: 0) * prompt + (usage?.completionTokens ?: 0) * completion
}

/** One draft: a (candidate, fixture, run) taken through the PRI-11 generator and the Form 14A shell. */
class DraftResult(
    val candidate: Candidate,
    val fixture: EvalFixture,
    val run: Int,
    /** The responses used, in attempt order (1 or 2). */
    val attempts: List<SavedResponse>,
    val firstTryValid: Boolean,
    val validAfterRetry: Boolean,
    /** Why there's no usable output besides invalid output: an [LlmError] code, or `not_saved` offline. */
    val error: String?,
    val analysis: DraftAnalysis?,
    /** Checks on the usable output; null when there is none. */
    val checks: OutputChecks?,
    val form14a: String?,
) {
    val cost get() = attempts.sumOf { it.cost ?: 0.0 }
    val latencyMs get() = attempts.sumOf { it.latencyMs }
    val providers get() = attempts.mapNotNull { it.provider }.distinct()
    val usedFreeVariant get() = attempts.any { it.requestedModel.endsWith(":free") }

    /** Usable, and every check passed. */
    val passes get() = validAfterRetry && checks?.passes == true
}

/** Waits between tries after a timeout, rate limit, or provider error (the job queue's backoff, shortened). */
val DEFAULT_TRANSIENT_DELAYS_MS = listOf(10_000L, 30_000L)

/**
 * Runs drafts. [liveClient] returns the PRI-11 client for a model ID, or null for offline runs (saved responses
 * only). Responses are saved as they come, so a stopped run loses nothing it paid for.
 */
class EvalRunner(
    private val store: ResponseStore,
    private val budget: Budget,
    private val validator: DraftAnalysisValidator,
    private val liveClient: (requestedModel: String, candidate: Candidate) -> LlmClient?,
    private val prices: Map<String, Price>,
    private val transientDelaysMs: List<Long> = DEFAULT_TRANSIENT_DELAYS_MS,
    private val lookupCost: (generationId: String) -> Double? = { null },
) {
    fun runDraft(
        candidate: Candidate,
        fixture: EvalFixture,
        run: Int,
        useFree: Boolean,
    ): DraftResult {
        val requested = if (useFree && candidate.freeId != null) candidate.freeId else candidate.id
        val live = liveClient(requested, candidate)
        val promptText = buildDraftPrompt(fixture.intake, fixture.template).joinToString("\n") { it.content }
        var tries = 0
        while (true) {
            val recorder =
                RecordingLlmClient(
                    store = store,
                    live = live,
                    requestedModel = requested,
                    pathFor = { attempt -> store.path(PROMPT_VERSION, candidate.id, fixture.id, run, attempt) },
                    budget = budget,
                    estimateCost = { usage -> prices[requested]?.cost(usage) ?: 0.0 },
                    lookupCost = lookupCost,
                )
            val (analysis, error) =
                try {
                    DraftAnalysisGenerator(recorder, validator).generateDraftAnalysis(fixture.intake, fixture.template).analysis to null
                } catch (e: LlmException) {
                    if (e.error != LlmError.INVALID_OUTPUT && tries < transientDelaysMs.size) {
                        Thread.sleep(transientDelaysMs[tries++])
                        continue
                    }
                    null to e.error.code.takeIf { e.error != LlmError.INVALID_OUTPUT }
                } catch (_: NotSavedException) {
                    null to "not_saved"
                }
            val first = recorder.used.firstOrNull()
            return DraftResult(
                candidate = candidate,
                fixture = fixture,
                run = run,
                attempts = recorder.used.toList(),
                firstTryValid = first != null && validator.check(first.content, fixture.template) is DraftAnalysisCheck.Valid,
                validAfterRetry = analysis != null,
                error = error,
                analysis = analysis,
                checks = analysis?.let { checkOutput(it, fixture, promptText) },
                form14a = analysis?.let { renderForm14AText(buildForm14A(form14aInput(fixture, it))) },
            )
        }
    }

    /** First attempts not yet saved for these drafts: the calls a run will make, before any retries. */
    fun unsavedFirstAttempts(
        candidate: Candidate,
        fixtures: List<EvalFixture>,
        runs: IntRange,
    ): Int =
        fixtures.sumOf { f ->
            runs.count { run -> store.read(store.path(PROMPT_VERSION, candidate.id, f.id, run, 1)) == null }
        }
}

/** The shell as PRI-29 will fill it: the client as plaintiff, defendants as named, place of trial left blank. */
fun form14aInput(
    fixture: EvalFixture,
    analysis: DraftAnalysis,
) = Form14AInput(
    template = fixture.template,
    plaintiffs = listOf(fixture.clientName),
    defendants = fixture.defendants,
    relief = analysis.relief,
    materialFacts = analysis.materialFacts,
    placeOfTrial = "",
    // Rule 76 default is an open decision (PRI-29); the eval doesn't depend on it.
    simplified = false,
)
