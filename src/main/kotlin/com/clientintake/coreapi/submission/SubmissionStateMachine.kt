package com.clientintake.coreapi.submission

import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditActor
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.db.jooq.enums.DeclineReason
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.AUTHORIZED
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.CERTIFIED
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.CONFLICT_REVIEW
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.DECLINED
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.DRAFTED
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.NEW
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.TRIAGE
import com.clientintake.coreapi.db.jooq.tables.references.APP_USER
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.error.ApiException
import com.clientintake.coreapi.error.FieldError
import io.micronaut.http.HttpStatus
import jakarta.inject.Singleton
import org.jooq.DSLContext
import java.util.UUID

/** Something that changes a submission's status (LLD §7). Each event is recorded as exactly one [auditAction]. */
enum class SubmissionEvent(
    val auditAction: AuditAction,
) {
    /** Assign (or re-assign) a firm user. */
    ASSIGN(AuditAction.SUBMISSION_ASSIGNED),
    ACCEPT(AuditAction.SUBMISSION_ACCEPTED),
    DECLINE(AuditAction.SUBMISSION_DECLINED),
    AUTHORIZE(AuditAction.SUBMISSION_AUTHORIZED),

    /** A conflict re-check found a new unresolved match after authorization. */
    REOPEN_FOR_CONFLICTS(AuditAction.SUBMISSION_REOPENED_FOR_CONFLICTS),

    /** A draft generation job finished. On `drafted` this is a new version. */
    DRAFT_COMPLETED(AuditAction.DRAFT_COMPLETED),
    CERTIFY(AuditAction.DRAFT_CERTIFIED),
}

/** Every allowed (status, event) pair and the status it leads to. Anything missing is a 409. */
private val TRANSITIONS: Map<Pair<SubmissionStatus, SubmissionEvent>, SubmissionStatus> =
    mapOf(
        (NEW to SubmissionEvent.ASSIGN) to TRIAGE,
        (TRIAGE to SubmissionEvent.ASSIGN) to TRIAGE,
        (TRIAGE to SubmissionEvent.ACCEPT) to CONFLICT_REVIEW,
        (NEW to SubmissionEvent.DECLINE) to DECLINED,
        (TRIAGE to SubmissionEvent.DECLINE) to DECLINED,
        (CONFLICT_REVIEW to SubmissionEvent.DECLINE) to DECLINED,
        (CONFLICT_REVIEW to SubmissionEvent.AUTHORIZE) to AUTHORIZED,
        (AUTHORIZED to SubmissionEvent.REOPEN_FOR_CONFLICTS) to CONFLICT_REVIEW,
        (AUTHORIZED to SubmissionEvent.DRAFT_COMPLETED) to DRAFTED,
        (DRAFTED to SubmissionEvent.DRAFT_COMPLETED) to DRAFTED,
        (DRAFTED to SubmissionEvent.CERTIFY) to CERTIFIED,
    )

/**
 * The status [event] moves a submission in status [from] to. Throws 409 `INVALID_STATE` if the transition isn't
 * allowed. Pure: [SubmissionStateMachine] is what applies it.
 */
fun transition(
    from: SubmissionStatus,
    event: SubmissionEvent,
): SubmissionStatus =
    TRANSITIONS[from to event]
        ?: throw ApiException(
            HttpStatus.CONFLICT,
            "INVALID_STATE",
            "A submission in ${from.literal} does not allow ${event.name.lowercase()}",
        )

/**
 * The only writer of `submission.status`. Each method locks the submission row, checks the transition, updates the
 * status, and records exactly one audit event (entity `submission`, metadata `fromStatus` and `toStatus` plus the
 * method's own). Pass the [DSLContext] of the caller's transaction so the change and its event commit together.
 *
 * The submission must belong to the actor's firm; otherwise it is reported as 404. Controllers should load it with
 * `fetchFirmOwned` first so another firm's submission returns 403.
 */
@Singleton
class SubmissionStateMachine(
    private val auditLog: AuditLog,
) {
    /**
     * Assigns [assigneeId] (`new` → `triage`, or re-assigns in `triage`). The assignee must be an active user of the
     * actor's firm, otherwise 422 `VALIDATION_FAILED` on `userId`.
     */
    fun assign(
        tx: DSLContext,
        actor: AuditActor,
        submissionId: UUID,
        assigneeId: UUID,
    ): SubmissionStatus {
        val from = lockStatus(tx, actor, submissionId)
        val to = transition(from, SubmissionEvent.ASSIGN)
        requireActiveFirmUser(tx, actor.firmId, assigneeId)
        tx
            .update(SUBMISSION)
            .set(SUBMISSION.STATUS, to)
            .set(SUBMISSION.ASSIGNED_TO, assigneeId)
            .where(SUBMISSION.ID.eq(submissionId))
            .execute()
        record(tx, actor, submissionId, SubmissionEvent.ASSIGN, from, to, mapOf("assigneeId" to assigneeId))
        return to
    }

    /** Declines the submission, storing [reason] on it and in the audit event. */
    fun decline(
        tx: DSLContext,
        actor: AuditActor,
        submissionId: UUID,
        reason: DeclineReason,
    ): SubmissionStatus {
        val from = lockStatus(tx, actor, submissionId)
        val to = transition(from, SubmissionEvent.DECLINE)
        tx
            .update(SUBMISSION)
            .set(SUBMISSION.STATUS, to)
            .set(SUBMISSION.DECLINE_REASON, reason)
            .where(SUBMISSION.ID.eq(submissionId))
            .execute()
        record(tx, actor, submissionId, SubmissionEvent.DECLINE, from, to, mapOf("reasonCode" to reason))
        return to
    }

    /**
     * Applies an event that changes only the status (accept, authorize, reopen, draft completed, certify).
     * [metadata] adds IDs to the audit event, e.g. `authorizationId`, `draftId`, or `certificationId`; the event is
     * the audit record of that action, so callers must not record another one for it.
     */
    fun apply(
        tx: DSLContext,
        actor: AuditActor,
        submissionId: UUID,
        event: SubmissionEvent,
        metadata: Map<String, Any> = emptyMap(),
    ): SubmissionStatus {
        require(event != SubmissionEvent.ASSIGN && event != SubmissionEvent.DECLINE) { "Use assign() or decline() for $event" }
        val from = lockStatus(tx, actor, submissionId)
        val to = transition(from, event)
        tx
            .update(SUBMISSION)
            .set(SUBMISSION.STATUS, to)
            .where(SUBMISSION.ID.eq(submissionId))
            .execute()
        record(tx, actor, submissionId, event, from, to, metadata)
        return to
    }

    /** Locks the row so concurrent transitions on one submission run one after the other. */
    private fun lockStatus(
        tx: DSLContext,
        actor: AuditActor,
        submissionId: UUID,
    ): SubmissionStatus =
        tx
            .select(SUBMISSION.STATUS)
            .from(SUBMISSION)
            .where(SUBMISSION.ID.eq(submissionId))
            .and(SUBMISSION.FIRM_ID.eq(actor.firmId))
            .forUpdate()
            .fetchOne(SUBMISSION.STATUS)
            ?: throw ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Not found")

    // One message for unknown, disabled, and other-firm users, so the response doesn't reveal other firms' users.
    private fun requireActiveFirmUser(
        tx: DSLContext,
        firmId: UUID,
        userId: UUID,
    ) {
        val active =
            tx.fetchExists(
                APP_USER,
                APP_USER.ID
                    .eq(userId)
                    .and(APP_USER.FIRM_ID.eq(firmId))
                    .and(APP_USER.DISABLED_AT.isNull),
            )
        if (!active) {
            throw ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY,
                "VALIDATION_FAILED",
                "Request validation failed",
                listOf(FieldError("userId", "must be an active user in your firm")),
            )
        }
    }

    private fun record(
        tx: DSLContext,
        actor: AuditActor,
        submissionId: UUID,
        event: SubmissionEvent,
        from: SubmissionStatus,
        to: SubmissionStatus,
        metadata: Map<String, Any>,
    ) {
        auditLog.record(
            tx,
            actor,
            event.auditAction,
            AuditEntity.SUBMISSION,
            submissionId,
            metadata + mapOf("fromStatus" to from, "toStatus" to to),
        )
    }
}
