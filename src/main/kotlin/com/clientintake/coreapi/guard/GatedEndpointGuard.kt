package com.clientintake.coreapi.guard

import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.db.jooq.enums.ConflictResolution
import com.clientintake.coreapi.db.jooq.enums.DraftStatus
import com.clientintake.coreapi.db.jooq.tables.records.SubmissionRecord
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_MATCH
import com.clientintake.coreapi.db.jooq.tables.references.DRAFT
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.error.ApiException
import io.micronaut.http.HttpStatus
import jakarta.inject.Singleton
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.util.UUID

/**
 * The shared guard for gated endpoints (LLD §9.1): resolve, authorize, draft, certify, and download.
 *
 * [run] opens one transaction, locks the submission row `FOR UPDATE` for the rest of it, and checks in this order:
 * 1. 401: done earlier by Micronaut Security (no [CurrentUser] without a valid token).
 * 2. 403 `FORBIDDEN`: a lawyer-only endpoint and the user isn't a lawyer, or the submission belongs to another firm
 *    (404 `NOT_FOUND` if it doesn't exist).
 * 3. 409 `INVALID_STATE`: the status doesn't allow the endpoint ([GatedEndpoint.allowedStatuses], LLD §9.2), or the
 *    endpoint needs the latest completed draft and the path's draft isn't it
 *    ([GatedEndpoint.latestCompletedDraftOnly]).
 * 4. 409 `MATTER_DECLINED`: a current conflict match is resolved as `decline`.
 * 5. 422 `PRECONDITION_FAILED`: the endpoint's preconditions, then the request's own, all reported together as
 *    `fields`.
 * 6. The handler, in the same transaction, so its write and audit event commit together or not at all.
 *
 * The row lock makes concurrent gated requests (and conflict checks) on one submission run one after the other: the
 * second one sees the first one's result, e.g. a status that no longer allows it.
 */
@Singleton
class GatedEndpointGuard(
    private val dsl: DSLContext,
) {
    /**
     * Runs [handler] for [endpoint] if every check passes. [id] is the path ID: a draft for endpoints that
     * [target a draft][GatedEndpoint.targetsDraft], a submission otherwise. [preconditions] are the request's own
     * (body values, LSO number, see [Preconditions.lsoNumberMatches]); they run after the endpoint's.
     */
    fun <T> run(
        user: CurrentUser,
        endpoint: GatedEndpoint,
        id: UUID,
        preconditions: List<Precondition> = emptyList(),
        handler: (GuardContext) -> T,
    ): T {
        if (endpoint.lawyerOnly) user.requireLawyer()
        return dsl.transactionResult { cfg ->
            val tx = DSL.using(cfg)
            val draftId = if (endpoint.targetsDraft) id else null
            val submission = lockSubmission(tx, user, draftId?.let { submissionOfDraft(tx, it) } ?: id)
            val ctx = GuardContext(tx, user, submission, draftId)
            checkStatus(endpoint, submission)
            if (endpoint.latestCompletedDraftOnly) checkLatestCompletedDraft(tx, submission.id!!, draftId!!)
            checkNotDeclined(tx, submission.id!!)
            checkPreconditions(ctx, endpoint.preconditions + preconditions)
            handler(ctx)
        }
    }

    private fun submissionOfDraft(
        tx: DSLContext,
        draftId: UUID,
    ): UUID =
        tx
            .select(DRAFT.SUBMISSION_ID)
            .from(DRAFT)
            .where(DRAFT.ID.eq(draftId))
            .fetchOne(DRAFT.SUBMISSION_ID)
            ?: throw ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Not found")

    /** Locks first, then checks the firm: the row must not change between the checks and the handler. */
    private fun lockSubmission(
        tx: DSLContext,
        user: CurrentUser,
        submissionId: UUID,
    ): SubmissionRecord {
        val submission =
            tx
                .selectFrom(SUBMISSION)
                .where(SUBMISSION.ID.eq(submissionId))
                .forUpdate()
                .fetchOne()
        user.requireSameFirm(submission?.firmId)
        return submission!!
    }

    private fun checkStatus(
        endpoint: GatedEndpoint,
        submission: SubmissionRecord,
    ) {
        val status = submission.status!!
        if (status !in endpoint.allowedStatuses) {
            throw ApiException(
                HttpStatus.CONFLICT,
                "INVALID_STATE",
                "A submission in ${status.literal} does not allow ${endpoint.name.lowercase()}",
            )
        }
    }

    // Any newer version blocks, whatever its status: a queued or running one may still complete, and a failed one means
    // the lawyer asked for a new draft. The submission lock keeps new versions out until the transaction ends.
    private fun checkLatestCompletedDraft(
        tx: DSLContext,
        submissionId: UUID,
        draftId: UUID,
    ) {
        val (version, status) =
            tx
                .select(DRAFT.VERSION, DRAFT.STATUS)
                .from(DRAFT)
                .where(DRAFT.ID.eq(draftId))
                .fetchSingle()
        val newer =
            tx.fetchExists(DRAFT, DRAFT.SUBMISSION_ID.eq(submissionId).and(DRAFT.VERSION.gt(version)))
        val problem =
            when {
                newer -> "A newer draft version exists"
                status != DraftStatus.COMPLETED -> "The draft is ${status!!.literal}, not completed"
                else -> return
            }
        throw ApiException(HttpStatus.CONFLICT, "INVALID_STATE", problem)
    }

    // Superseded matches are ignored, as everywhere else: a match a re-check no longer finds no longer applies.
    private fun checkNotDeclined(
        tx: DSLContext,
        submissionId: UUID,
    ) {
        val declined =
            tx.fetchExists(
                CONFLICT_MATCH,
                CONFLICT_MATCH.SUBMISSION_ID
                    .eq(submissionId)
                    .and(CONFLICT_MATCH.SUPERSEDED_AT.isNull)
                    .and(CONFLICT_MATCH.RESOLUTION.eq(ConflictResolution.DECLINE)),
            )
        if (declined) throw ApiException(HttpStatus.CONFLICT, "MATTER_DECLINED", "A conflict was resolved as decline")
    }

    private fun checkPreconditions(
        ctx: GuardContext,
        preconditions: List<Precondition>,
    ) {
        val failures = preconditions.flatMap { it.failures(ctx) }
        if (failures.isNotEmpty()) {
            throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "PRECONDITION_FAILED", "Preconditions not met", failures)
        }
    }
}
