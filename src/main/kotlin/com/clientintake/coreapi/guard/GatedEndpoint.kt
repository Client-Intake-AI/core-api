package com.clientintake.coreapi.guard

import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.db.jooq.enums.ConflictStatus
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.AUTHORIZED
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.CERTIFIED
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.CONFLICT_REVIEW
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.DRAFTED
import com.clientintake.coreapi.db.jooq.tables.records.SubmissionRecord
import com.clientintake.coreapi.db.jooq.tables.references.CERTIFICATION
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_MATCH
import com.clientintake.coreapi.db.jooq.tables.references.LAWYER_AUTHORIZATION
import com.clientintake.coreapi.error.FieldError
import org.jooq.DSLContext
import java.util.UUID

/** What a gated handler and its preconditions see: the guard's transaction and the locked submission. */
class GuardContext(
    /** The request's transaction. Write the change and its audit event with it. */
    val tx: DSLContext,
    val user: CurrentUser,
    /** The submission, locked `FOR UPDATE` until the transaction ends. */
    val submission: SubmissionRecord,
    /** The draft in the path, for `/drafts/:id/...` endpoints; null otherwise. */
    val draftId: UUID?,
)

/**
 * One precondition of a gated endpoint (LLD §9.1, the 422 check). Returns what is missing, one [FieldError] per
 * problem, or an empty list when it holds. Messages are returned to the caller, so they must never echo client data.
 */
fun interface Precondition {
    fun failures(ctx: GuardContext): List<FieldError>
}

/**
 * The gated endpoints (LLD §9.1) and the rules the guard applies to each, as data:
 * - [allowedStatuses]: the status-to-endpoint matrix (LLD §9.2). Any other status is 409 `INVALID_STATE`.
 * - [lawyerOnly]: needs the `lawyer` role (403 otherwise).
 * - [preconditions]: the endpoint's preconditions that depend only on stored state. Preconditions on the request body
 *   (resolution value, attestations, LSO number) are passed by the endpoint itself, see [GatedEndpointGuard.run].
 * - [targetsDraft]: the path ID is a draft (`/drafts/:id/...`) rather than a submission.
 * - [latestCompletedDraftOnly]: the draft in the path must be `completed` and the submission's newest version
 *   (409 `INVALID_STATE` otherwise, checked with the status).
 */
enum class GatedEndpoint(
    val allowedStatuses: Set<SubmissionStatus>,
    val lawyerOnly: Boolean,
    val preconditions: List<Precondition>,
    val targetsDraft: Boolean = false,
    val latestCompletedDraftOnly: Boolean = false,
) {
    /** `POST /submissions/:id/conflicts/:matchId/resolve` (PRI-28). */
    RESOLVE_CONFLICT(setOf(CONFLICT_REVIEW), lawyerOnly = true, preconditions = emptyList()),

    /** `POST /submissions/:id/authorize` (PRI-28). */
    AUTHORIZE(
        setOf(CONFLICT_REVIEW),
        lawyerOnly = true,
        preconditions = listOf(Preconditions.conflictCheckCompleted, Preconditions.allMatchesResolved),
    ),

    /** `POST /submissions/:id/draft` (PRI-29). On `drafted` it starts a new version. */
    DRAFT(setOf(AUTHORIZED, DRAFTED), lawyerOnly = false, preconditions = listOf(Preconditions.authorizationExists)),

    /** `POST /drafts/:id/certify` (PRI-30). */
    CERTIFY(
        setOf(DRAFTED),
        lawyerOnly = true,
        preconditions = emptyList(),
        targetsDraft = true,
        latestCompletedDraftOnly = true,
    ),

    /** `GET /drafts/:id/download` (PRI-31). */
    DOWNLOAD(setOf(CERTIFIED), lawyerOnly = false, preconditions = listOf(Preconditions.draftCertified), targetsDraft = true),
}

/** Preconditions shared by gated endpoints. Each names the field the caller can act on. */
object Preconditions {
    /** The latest conflict check finished: `conflict_status` is not `pending` or `failed`. */
    val conflictCheckCompleted =
        Precondition { ctx ->
            when (ctx.submission.conflictStatus) {
                ConflictStatus.PENDING, ConflictStatus.FAILED ->
                    listOf(FieldError("conflictStatus", "the latest conflict check must have completed"))
                else -> emptyList()
            }
        }

    /** Every current (not superseded) conflict match has a resolution. */
    val allMatchesResolved =
        Precondition { ctx ->
            val unresolved =
                ctx.tx.fetchExists(
                    CONFLICT_MATCH,
                    CONFLICT_MATCH.SUBMISSION_ID
                        .eq(ctx.submission.id)
                        .and(CONFLICT_MATCH.SUPERSEDED_AT.isNull)
                        .and(CONFLICT_MATCH.RESOLUTION.isNull),
                )
            if (unresolved) listOf(FieldError("conflictMatches", "every conflict match must be resolved")) else emptyList()
        }

    /** A lawyer has authorized the submission. */
    val authorizationExists =
        Precondition { ctx ->
            val authorized = ctx.tx.fetchExists(LAWYER_AUTHORIZATION, LAWYER_AUTHORIZATION.SUBMISSION_ID.eq(ctx.submission.id))
            if (authorized) emptyList() else listOf(FieldError("authorization", "a lawyer must authorize the submission first"))
        }

    /** The draft in the path has been certified. */
    val draftCertified =
        Precondition { ctx ->
            val certified = ctx.tx.fetchExists(CERTIFICATION, CERTIFICATION.DRAFT_ID.eq(ctx.draftId))
            if (certified) emptyList() else listOf(FieldError("draft", "the draft must be certified"))
        }

    /** A lawyer attestation's name is present (LLD §9.1). Presence only: the profile's name is what is shown. */
    fun lawyerNamePresent(submitted: String?) =
        Precondition {
            if (submitted.isNullOrBlank()) listOf(FieldError("lawyerName", "is required")) else emptyList()
        }

    /** A required attestation checkbox ([field] in the body) was sent as `true`. Missing or `false` fails. */
    fun attested(
        field: String,
        value: Boolean?,
    ) = Precondition {
        if (value == true) emptyList() else listOf(FieldError(field, "must be confirmed"))
    }

    /**
     * The LSO number sent with a lawyer attestation (authorize, certify) is present and matches the signed-in lawyer's
     * profile. Lawyer-only endpoints pass it to the guard with the submitted value.
     */
    fun lsoNumberMatches(submitted: String?) =
        Precondition { ctx ->
            when {
                submitted.isNullOrBlank() -> listOf(FieldError("lsoNumber", "is required"))
                submitted.trim() != ctx.user.lsoNumber -> listOf(FieldError("lsoNumber", "must match the LSO number on your profile"))
                else -> emptyList()
            }
        }
}
