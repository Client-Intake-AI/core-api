package com.clientintake.coreapi.conflicts

import com.clientintake.coreapi.audit.AuditActor
import com.clientintake.coreapi.db.jooq.enums.ConflictStatus
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_MATCH
import com.clientintake.coreapi.db.jooq.tables.references.FIRM
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.intake.CoreFields
import com.clientintake.coreapi.jobs.Job
import com.clientintake.coreapi.jobs.JobFailedException
import com.clientintake.coreapi.jobs.JobHandler
import com.clientintake.coreapi.jobs.JobQueue
import com.clientintake.coreapi.submission.SubmissionEvent
import com.clientintake.coreapi.submission.SubmissionStateMachine
import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode
import jakarta.inject.Singleton
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Job type of the conflict check (LLD §8.2), entity = submission. Enqueued by public intake for each new submission
 * and by `POST /submissions/:id/conflicts/check`.
 */
const val CONFLICT_CHECK_JOB = "conflict_check"

/** The names a submission is checked under: the client, then the opposing parties, others involved, and insurer. */
internal fun enteredNames(
    clientName: String,
    answers: JsonNode,
): List<String> = listOf(clientName) + otherPartyNames(answers)

/** The names in [CoreFields.CONFLICT_CHECKED], all optional (PRI-69). */
private fun otherPartyNames(answers: JsonNode): List<String> = CoreFields.CONFLICT_CHECKED.flatMap { it.texts(answers) }

/**
 * True when [answers] name no other party to check (PRI-69): only the client's own name is compared, so a `clear`
 * result proves little. A name the matcher would skip (it normalizes to "", e.g. blank or only a legal suffix) doesn't
 * count.
 */
internal fun noOtherParties(answers: JsonNode): Boolean = otherPartyNames(answers).none { normalizeName(it).isNotEmpty() }

/**
 * "Re-check needed" (F11): the conflict list changed after the submission's last completed check. False while a
 * check is pending, because that check reads the list as it is when it runs.
 */
fun recheckNeeded(
    conflictStatus: ConflictStatus,
    conflictCheckedAt: OffsetDateTime?,
    conflictListUpdatedAt: OffsetDateTime?,
): Boolean =
    conflictStatus != ConflictStatus.PENDING &&
        conflictCheckedAt != null &&
        conflictListUpdatedAt != null &&
        conflictCheckedAt < conflictListUpdatedAt

/**
 * Runs the conflict check for one submission (PRI-25). Matches are flags for a lawyer, never decisions.
 *
 * One transaction: lock the firm row `FOR SHARE` (a conflict list change locks it for update, so the check either
 * sees the change or finishes first and is then older than `conflict_list_updated_at`), lock the submission, match
 * its names against the firm's active entries, and reconcile `conflict_match`:
 * - a current match found again (same record and entered name) is kept with its resolution;
 * - a current match not found again is superseded (`superseded_at`), never deleted;
 * - a new match is inserted unresolved.
 *
 * Then `conflict_status` is `clear` (no current matches), `review_needed` (any unresolved), or `resolved`, and
 * `conflict_checked_at` and `conflict_no_other_parties` ([noOtherParties]) are set, in the same update. An
 * `authorized` submission with a new match goes back to `conflict_review` through the state machine, which writes the
 * audit event. Running it again with nothing changed changes nothing but
 * `conflict_checked_at`, so redelivery is safe.
 */
@Singleton
class ConflictCheck(
    private val dsl: DSLContext,
    private val conflictList: ConflictList,
    private val matcher: ConflictMatcher,
    private val stateMachine: SubmissionStateMachine,
    private val jobQueue: JobQueue,
    private val jsonMapper: JsonMapper,
) : JobHandler {
    override val type = CONFLICT_CHECK_JOB

    override fun handle(job: Job) {
        dsl.transaction { cfg -> check(DSL.using(cfg), job.entityId) }
    }

    /**
     * Sets `failed` once the job has no attempts left. Only the status changes: matches, intake data, and
     * `conflict_no_other_parties` (the last completed check's) stay as they were. Skipped if a newer check has been
     * queued since (it owns the `pending` status now).
     */
    override fun onFailed(job: Job) {
        dsl.transaction { cfg ->
            val tx = DSL.using(cfg)
            // Lock first: a re-run that queued a job and set `pending` is then either committed (and its job seen)
            // or waits for this transaction and sets `pending` after it.
            tx
                .selectOne()
                .from(SUBMISSION)
                .where(SUBMISSION.ID.eq(job.entityId))
                .forUpdate()
                .execute()
            if (jobQueue.activeJob(tx, CONFLICT_CHECK_JOB, job.entityId) != null) return@transaction
            tx
                .update(SUBMISSION)
                .set(SUBMISSION.CONFLICT_STATUS, ConflictStatus.FAILED)
                .where(SUBMISSION.ID.eq(job.entityId))
                .and(SUBMISSION.CONFLICT_STATUS.eq(ConflictStatus.PENDING))
                .execute()
        }
    }

    private fun check(
        tx: DSLContext,
        submissionId: UUID,
    ) {
        val firmId =
            tx
                .select(SUBMISSION.FIRM_ID)
                .from(SUBMISSION)
                .where(SUBMISSION.ID.eq(submissionId))
                .fetchOne(SUBMISSION.FIRM_ID)
                ?: throw JobFailedException("SUBMISSION_NOT_FOUND")
        tx
            .selectOne()
            .from(FIRM)
            .where(FIRM.ID.eq(firmId))
            .forShare()
            .execute()
        val submission =
            tx
                .select(SUBMISSION.STATUS, SUBMISSION.CLIENT_NAME, SUBMISSION.ANSWERS)
                .from(SUBMISSION)
                .where(SUBMISSION.ID.eq(submissionId))
                .forUpdate()
                .fetchSingle()
        val answers = jsonMapper.readValue(submission.value3()!!.data(), JsonNode::class.java)!!
        val found = matcher.match(enteredNames(submission.value2()!!, answers), conflictList.activeCandidates(tx, firmId))

        val current =
            tx
                .select(CONFLICT_MATCH.ID, CONFLICT_MATCH.RECORD_ID, CONFLICT_MATCH.ENTERED_NAME, CONFLICT_MATCH.RESOLUTION)
                .from(CONFLICT_MATCH)
                .where(CONFLICT_MATCH.SUBMISSION_ID.eq(submissionId), CONFLICT_MATCH.SUPERSEDED_AT.isNull)
                .fetch()
        val foundKeys = found.map { it.recordId to it.enteredName }.toSet()
        val (kept, stale) = current.partition { (_, recordId, enteredName) -> (recordId!! to enteredName!!) in foundKeys }
        if (stale.isNotEmpty()) {
            tx
                .update(CONFLICT_MATCH)
                .set(CONFLICT_MATCH.SUPERSEDED_AT, DSL.field("clock_timestamp()", OffsetDateTime::class.java))
                .where(CONFLICT_MATCH.ID.`in`(stale.map { it.value1() }))
                .execute()
        }
        val keptKeys = kept.map { (_, recordId, enteredName) -> recordId!! to enteredName!! }.toSet()
        val added =
            found
                .filter { (it.recordId to it.enteredName) !in keptKeys }
                .map { m ->
                    tx
                        .insertInto(CONFLICT_MATCH)
                        .set(CONFLICT_MATCH.SUBMISSION_ID, submissionId)
                        .set(CONFLICT_MATCH.RECORD_ID, m.recordId)
                        .set(CONFLICT_MATCH.ENTERED_NAME, m.enteredName)
                        .set(CONFLICT_MATCH.MATCHED_ON, m.matchedOn)
                        .set(CONFLICT_MATCH.RISK, m.risk)
                        .returningResult(CONFLICT_MATCH.ID)
                        .fetchSingle()
                        .value1()!!
                }

        val conflictStatus =
            when {
                kept.isEmpty() && added.isEmpty() -> ConflictStatus.CLEAR
                added.isNotEmpty() || kept.any { it.value4() == null } -> ConflictStatus.REVIEW_NEEDED
                else -> ConflictStatus.RESOLVED
            }
        // clock_timestamp(), not now(): the firm lock may have been granted after this transaction began, and the
        // check must not look older than a list change it has seen.
        tx
            .update(SUBMISSION)
            .set(SUBMISSION.CONFLICT_STATUS, conflictStatus)
            .set(SUBMISSION.CONFLICT_CHECKED_AT, DSL.field("clock_timestamp()", OffsetDateTime::class.java))
            .set(SUBMISSION.CONFLICT_NO_OTHER_PARTIES, noOtherParties(answers))
            .where(SUBMISSION.ID.eq(submissionId))
            .execute()

        if (submission.value1() == SubmissionStatus.AUTHORIZED && added.isNotEmpty()) {
            stateMachine.apply(
                tx,
                AuditActor(firmId, null),
                submissionId,
                SubmissionEvent.REOPEN_FOR_CONFLICTS,
                mapOf("matchIds" to added),
            )
        }
    }
}
