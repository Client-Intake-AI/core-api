package com.clientintake.coreapi.drafting

import com.clientintake.coreapi.audit.AuditActor
import com.clientintake.coreapi.db.jooq.enums.DraftStatus
import com.clientintake.coreapi.db.jooq.enums.MatterType
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import com.clientintake.coreapi.db.jooq.tables.references.DRAFT
import com.clientintake.coreapi.db.jooq.tables.references.JOB
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.intake.IntakeQuestion
import com.clientintake.coreapi.jobs.Job
import com.clientintake.coreapi.jobs.JobFailedException
import com.clientintake.coreapi.jobs.JobHandler
import com.clientintake.coreapi.llm.LlmException
import com.clientintake.coreapi.submission.SubmissionEvent
import com.clientintake.coreapi.submission.SubmissionStateMachine
import io.micronaut.core.type.Argument
import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode
import jakarta.inject.Singleton
import org.jooq.DSLContext
import org.jooq.JSONB
import org.jooq.impl.DSL
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Job type of draft generation (LLD §8.3), entity = draft. Enqueued by `POST /submissions/:id/draft`. */
const val DRAFT_GENERATION_JOB = "draft_generation"

/** Submission statuses a draft may complete in: the ones `POST /draft` allows (LLD §9.2). */
private val DRAFTABLE = setOf(SubmissionStatus.AUTHORIZED, SubmissionStatus.DRAFTED)

private val UNFINISHED = listOf(DraftStatus.QUEUED, DraftStatus.RUNNING)

/** What the job reads before calling the model. Client data: never log it. */
private class DraftJobInput(
    val draftId: UUID,
    val version: Int,
    val clientName: String,
    val matterType: MatterType,
    val answers: JsonNode,
    val questions: List<IntakeQuestion>,
    val placeOfTrial: String,
    val simplified: Boolean,
) {
    override fun toString() = "DraftJobInput(draftId=$draftId, version=$version)"
}

/**
 * Generates one draft Statement of Claim (PRI-29, LLD §8.3):
 * 1. marks the draft `running` and loads the intake and the matter template;
 * 2. calls the model for the validated analysis ([DraftAnalysisGenerator]);
 * 3. assembles the Form 14A shell from it ([draftForm14AInput]);
 * 4. in one transaction, saves the analysis, the Form 14A document and its text body, model, provider, prompt and
 *    template versions, sets the draft `completed`, and moves the submission to `drafted` through the state machine
 *    (whose `draft_completed` event is the audit record).
 *
 * Model failures throw [JobFailedException] with the LLM error code (`TIMEOUT`, `INVALID_OUTPUT`, ...) and are
 * retried by the queue; after the last attempt [onFailed] marks the draft `failed`. Failures a retry can't fix (the
 * template isn't approved, the submission is no longer `authorized` or `drafted`) mark the draft `failed` at once.
 * The submission and its intake data never change on failure (LLD §3.2).
 *
 * Idempotent: a draft that is already `completed` or `failed` is left alone.
 */
@Singleton
class DraftGeneration(
    private val dsl: DSLContext,
    private val generator: DraftAnalysisGenerator,
    private val templates: MatterTemplateSelector,
    private val stateMachine: SubmissionStateMachine,
    private val jsonMapper: JsonMapper,
) : JobHandler {
    private val log = LoggerFactory.getLogger(DraftGeneration::class.java)

    override val type = DRAFT_GENERATION_JOB

    override fun handle(job: Job) {
        val started = System.nanoTime()
        val input = start(job.entityId) ?: return
        val template =
            try {
                templates.forDrafting(input.matterType)
            } catch (_: TemplateNotApprovedException) {
                return fail(input.draftId, "TEMPLATE_NOT_APPROVED")
            } catch (_: UnsupportedMatterTypeException) {
                return fail(input.draftId, "UNSUPPORTED_MATTER_TYPE")
            }
        val result =
            try {
                val intake = DraftingIntake(input.clientName, input.matterType, input.answers, input.questions)
                generator.generateDraftAnalysis(intake, template)
            } catch (e: LlmException) {
                throw JobFailedException(e.error.code.uppercase())
            }
        val document =
            buildForm14A(
                draftForm14AInput(
                    template = template,
                    clientName = input.clientName,
                    defendants = defendantsFrom(input.answers),
                    analysis = result.analysis,
                    placeOfTrial = input.placeOfTrial,
                    simplified = input.simplified,
                ),
            )
        val completed = complete(input, result, document)
        log
            .atInfo()
            .addKeyValue("draftId", input.draftId)
            .addKeyValue("version", input.version)
            .addKeyValue("completed", completed)
            .addKeyValue("durationMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
            .log("draft generation")
    }

    /** Marks the draft `failed` with the job's last error code, unless it already finished. */
    override fun onFailed(job: Job) {
        val code =
            dsl
                .select(JOB.ERROR_CODE)
                .from(JOB)
                .where(JOB.ID.eq(job.id))
                .fetchOne(JOB.ERROR_CODE) ?: "UNEXPECTED_ERROR"
        fail(job.entityId, code)
    }

    /** Sets `running` and loads the input, or returns null when the draft has already finished (redelivery). */
    private fun start(draftId: UUID): DraftJobInput? =
        dsl.transactionResult { cfg ->
            val tx = DSL.using(cfg)
            val row =
                tx
                    .select(
                        DRAFT.STATUS,
                        DRAFT.VERSION,
                        DRAFT.PLACE_OF_TRIAL,
                        DRAFT.SIMPLIFIED,
                        SUBMISSION.CLIENT_NAME,
                        SUBMISSION.MATTER_TYPE,
                        SUBMISSION.ANSWERS,
                        SUBMISSION.QUESTIONS,
                    ).from(DRAFT)
                    .join(SUBMISSION)
                    .on(SUBMISSION.ID.eq(DRAFT.SUBMISSION_ID))
                    .where(DRAFT.ID.eq(draftId))
                    .fetchOne() ?: throw JobFailedException("DRAFT_NOT_FOUND")
            if (row[DRAFT.STATUS] !in UNFINISHED) return@transactionResult null
            tx
                .update(DRAFT)
                .set(DRAFT.STATUS, DraftStatus.RUNNING)
                .where(DRAFT.ID.eq(draftId))
                .and(DRAFT.STATUS.eq(DraftStatus.QUEUED))
                .execute()
            DraftJobInput(
                draftId = draftId,
                version = row[DRAFT.VERSION]!!,
                clientName = row[SUBMISSION.CLIENT_NAME]!!,
                matterType = row[SUBMISSION.MATTER_TYPE]!!,
                answers = jsonMapper.readValue(row[SUBMISSION.ANSWERS]!!.data(), JsonNode::class.java)!!,
                questions = jsonMapper.readValue(row[SUBMISSION.QUESTIONS]!!.data(), Argument.listOf(IntakeQuestion::class.java))!!,
                placeOfTrial = row[DRAFT.PLACE_OF_TRIAL].orEmpty(),
                simplified = row[DRAFT.SIMPLIFIED]!!,
            )
        }

    /**
     * Saves the output and moves the submission to `drafted`. Locks the submission, then the draft (the order
     * `POST /draft` takes them in). Returns false if the draft finished meanwhile, or failed because the submission
     * left `authorized`/`drafted` while the model ran (e.g. a re-check reopened it for conflicts).
     */
    private fun complete(
        input: DraftJobInput,
        result: DraftAnalysisResult,
        document: Form14A,
    ): Boolean =
        dsl.transactionResult { cfg ->
            val tx = DSL.using(cfg)
            val submission =
                tx
                    .select(SUBMISSION.ID, SUBMISSION.FIRM_ID, SUBMISSION.STATUS)
                    .from(SUBMISSION)
                    .join(DRAFT)
                    .on(DRAFT.SUBMISSION_ID.eq(SUBMISSION.ID))
                    .where(DRAFT.ID.eq(input.draftId))
                    .forUpdate()
                    .of(SUBMISSION)
                    .fetchSingle()
            val status =
                tx
                    .select(DRAFT.STATUS)
                    .from(DRAFT)
                    .where(DRAFT.ID.eq(input.draftId))
                    .forUpdate()
                    .fetchSingle(DRAFT.STATUS)
            if (status !in UNFINISHED) return@transactionResult false
            if (submission[SUBMISSION.STATUS] !in DRAFTABLE) {
                markFailed(tx, input.draftId, "SUBMISSION_STATE_CHANGED")
                return@transactionResult false
            }
            tx
                .update(DRAFT)
                .set(DRAFT.STATUS, DraftStatus.COMPLETED)
                .set(DRAFT.ANALYSIS, JSONB.valueOf(jsonMapper.writeValueAsString(result.analysis)))
                .set(DRAFT.DOCUMENT, JSONB.valueOf(jsonMapper.writeValueAsString(document)))
                .set(DRAFT.BODY, renderForm14AText(document))
                .set(DRAFT.MODEL, result.model)
                .set(DRAFT.PROVIDER, result.provider)
                .set(DRAFT.PROMPT_VERSION, result.promptVersion)
                .set(DRAFT.TEMPLATE_VERSION, result.templateVersion)
                .setNull(DRAFT.ERROR_CODE)
                .where(DRAFT.ID.eq(input.draftId))
                .execute()
            stateMachine.apply(
                tx,
                AuditActor(submission[SUBMISSION.FIRM_ID]!!, null),
                submission[SUBMISSION.ID]!!,
                SubmissionEvent.DRAFT_COMPLETED,
                mapOf("draftId" to input.draftId, "draftVersion" to input.version),
            )
            true
        }

    private fun fail(
        draftId: UUID,
        code: String,
    ) {
        dsl.transaction { cfg -> markFailed(DSL.using(cfg), draftId, code) }
        log
            .atWarn()
            .addKeyValue("draftId", draftId)
            .addKeyValue("errorCode", code)
            .log("draft generation failed")
    }

    // Only the draft: the submission's status and intake data stay as they were (LLD §3.2).
    private fun markFailed(
        tx: DSLContext,
        draftId: UUID,
        code: String,
    ) {
        tx
            .update(DRAFT)
            .set(DRAFT.STATUS, DraftStatus.FAILED)
            .set(DRAFT.ERROR_CODE, code)
            .where(DRAFT.ID.eq(draftId))
            .and(DRAFT.STATUS.`in`(UNFINISHED))
            .execute()
    }
}
