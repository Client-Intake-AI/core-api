package com.clientintake.coreapi.drafting

import com.clientintake.coreapi.llm.LlmClient
import com.clientintake.coreapi.llm.LlmError
import com.clientintake.coreapi.llm.LlmException
import com.clientintake.coreapi.llm.LlmMessage
import com.clientintake.coreapi.llm.LlmRequest
import com.clientintake.coreapi.llm.LlmRole
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

/** A validated analysis, with what to store alongside it on the draft. */
class DraftAnalysisResult(
    val analysis: DraftAnalysis,
    /** The model that produced [analysis], as the server reported it. */
    val model: String,
    /** The provider that served it, when the server says (OpenRouter does). */
    val provider: String?,
    val promptVersion: String,
    val templateVersion: String,
) {
    override fun toString() =
        "DraftAnalysisResult(model=$model, provider=$provider, promptVersion=$promptVersion, templateVersion=$templateVersion)"
}

/** One first try plus one retry with the validation errors fed back. */
private const val MAX_ATTEMPTS = 2

/**
 * Turns intake facts plus a matter template into a validated [DraftAnalysis] (PRI-11, LLD §8.3). Call it from the
 * worker, not a request thread: it blocks for the model call.
 */
@Singleton
class DraftAnalysisGenerator(
    private val llm: LlmClient,
    private val validator: DraftAnalysisValidator,
) {
    private val log = LoggerFactory.getLogger(DraftAnalysisGenerator::class.java)

    /**
     * Returns schema-valid output that follows the drafting rules, or throws [LlmException]: [LlmError.INVALID_OUTPUT]
     * after the one retry, or [LlmError.TIMEOUT], [LlmError.RATE_LIMITED], [LlmError.PROVIDER_ERROR] from the call
     * (not retried here: the job queue retries).
     */
    fun generateDraftAnalysis(
        intake: DraftingIntake,
        template: MatterTemplate,
    ): DraftAnalysisResult {
        val messages = buildDraftPrompt(intake, template).toMutableList()
        for (attempt in 1..MAX_ATTEMPTS) {
            val completion = llm.complete(LlmRequest(messages.toList(), validator.responseSchema))
            val check = validator.check(completion.content, template)
            val problems =
                when (check) {
                    is DraftAnalysisCheck.Valid -> emptyList()
                    is DraftAnalysisCheck.Invalid ->
                        if (completion.truncated) {
                            check.problems + "The response was cut off at the output limit. Keep it concise."
                        } else {
                            check.problems
                        }
                }
            log
                .atInfo()
                .addKeyValue("attempt", attempt)
                .addKeyValue("valid", check is DraftAnalysisCheck.Valid)
                .addKeyValue("problemCount", problems.size)
                .addKeyValue("truncated", completion.truncated)
                .addKeyValue("model", completion.model)
                .addKeyValue("provider", completion.provider)
                .addKeyValue("promptVersion", PROMPT_VERSION)
                .addKeyValue("template", template.id)
                .addKeyValue("templateVersion", template.version)
                .log("draft analysis attempt")
            if (check is DraftAnalysisCheck.Valid) {
                return DraftAnalysisResult(check.analysis, completion.model, completion.provider, PROMPT_VERSION, template.version)
            }
            messages += LlmMessage(LlmRole.ASSISTANT, completion.content)
            messages += retryFeedback(problems)
        }
        throw LlmException(LlmError.INVALID_OUTPUT)
    }
}
