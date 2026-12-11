package com.clientintake.coreapi.drafting

import com.clientintake.coreapi.audit.AuditActor
import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.db.jooq.tables.references.APP_USER
import com.clientintake.coreapi.db.jooq.tables.references.CERTIFICATION
import com.clientintake.coreapi.db.jooq.tables.references.DRAFT
import com.clientintake.coreapi.error.ErrorResponse
import com.clientintake.coreapi.guard.GatedEndpoint
import com.clientintake.coreapi.guard.GatedEndpointGuard
import com.clientintake.coreapi.guard.GuardContext
import com.clientintake.coreapi.guard.Preconditions
import com.clientintake.coreapi.submission.SubmissionEvent
import com.clientintake.coreapi.submission.SubmissionStateMachine
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.Post
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.micronaut.security.annotation.Secured
import io.micronaut.security.rules.SecurityRule
import io.micronaut.serde.annotation.Serdeable
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.time.OffsetDateTime
import java.util.UUID

@Serdeable
data class CertifyRequest(
    /**
     * Every factual allegation is verified against the client's instructions and the file, and every flagged gap is
     * resolved. Must be `true`.
     */
    val factsVerified: Boolean?,
    /** The causes of action, relief, and statutes are confirmed, and the claim is not frivolous (Rule 5.1-2). Must be `true`. */
    val lawConfirmed: Boolean?,
    /** The lawyer's name, as confirmed in the portal (pre-filled from `GET /auth/me`). */
    val lawyerName: String?,
    /** Must match the LSO number on the signed-in lawyer's profile. */
    val lsoNumber: String?,
)

@Serdeable
data class CertificationSummary(
    val id: UUID,
    val lawyerId: UUID,
    /** The profile's name. */
    val lawyerName: String,
    val lsoNumber: String,
    val certifiedAt: OffsetDateTime,
)

@Serdeable
data class CertifyResponse(
    val draftId: UUID,
    val version: Int,
    val submissionId: UUID,
    /** The submission's status: always `certified`. */
    @field:Schema(
        type = "string",
        allowableValues = ["new", "triage", "conflict_review", "authorized", "drafted", "certified", "declined"],
    )
    val status: String,
    val certification: CertificationSummary,
)

/**
 * Draft certification (F9, LLD §8.4): a lawyer attests to the latest completed draft, which unlocks download. Runs
 * through [GatedEndpointGuard]: lawyers only, `drafted` only, the latest completed version only, and no `decline`.
 */
@Controller
@Tag(name = "drafts")
@Secured(SecurityRule.IS_AUTHENTICATED)
@SecurityRequirement(name = "firebase")
open class CertifyController(
    private val guard: GatedEndpointGuard,
    private val stateMachine: SubmissionStateMachine,
) {
    @Post("/drafts/{id}/certify")
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(
        operationId = "certifyDraft",
        summary =
            "Certify a draft. Records the certification and moves the submission to `certified`, which enables " +
                "download. Only the submission's latest version, once completed, can be certified.",
    )
    @ApiResponse(responseCode = "200", description = "Certified")
    @ApiResponse(
        responseCode = "401",
        description = "Missing or invalid token",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "403",
        description = "Not a lawyer, or the draft belongs to another firm",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "404",
        description = "No such draft",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "409",
        description =
            "`INVALID_STATE`: the submission isn't `drafted`, the draft isn't `completed`, or a newer version exists " +
                "(whatever its status). `MATTER_DECLINED`: a match was resolved as `decline`.",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "422",
        description =
            "`PRECONDITION_FAILED`: `factsVerified` or `lawConfirmed` is missing or not `true`, `lawyerName` or " +
                "`lsoNumber` is missing, or the LSO number doesn't match your profile",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    open fun certify(
        @PathVariable id: UUID,
        @Body body: CertifyRequest,
        user: CurrentUser,
    ): CertifyResponse {
        val preconditions =
            listOf(
                Preconditions.attested("factsVerified", body.factsVerified),
                Preconditions.attested("lawConfirmed", body.lawConfirmed),
                Preconditions.lawyerNamePresent(body.lawyerName),
                Preconditions.lsoNumberMatches(body.lsoNumber),
            )
        return guard.run(user, GatedEndpoint.CERTIFY, id, preconditions) { ctx -> certify(ctx) }
    }

    // The LSO number stored is the profile's, which the guard has just checked the submitted one against. The
    // attestations are stored as given; the guard only lets `true` through.
    private fun certify(ctx: GuardContext): CertifyResponse {
        val submissionId = ctx.submission.id!!
        val draftId = ctx.draftId!!
        val certificationId =
            ctx.tx
                .insertInto(CERTIFICATION)
                .set(CERTIFICATION.DRAFT_ID, draftId)
                .set(CERTIFICATION.LAWYER_ID, ctx.user.id)
                .set(CERTIFICATION.LSO_NUMBER, ctx.user.lsoNumber!!)
                .set(CERTIFICATION.FACTS_VERIFIED, true)
                .set(CERTIFICATION.LAW_CONFIRMED, true)
                .returningResult(CERTIFICATION.ID)
                .fetchSingle()
                .value1()!!
        val version = ctx.tx.fetchValue(DRAFT.VERSION, DRAFT.ID.eq(draftId))!!
        val status =
            stateMachine.apply(
                ctx.tx,
                AuditActor(ctx.user.firmId, ctx.user.id),
                submissionId,
                SubmissionEvent.CERTIFY,
                mapOf("certificationId" to certificationId, "draftId" to draftId, "draftVersion" to version),
            )
        val certification =
            ctx.tx
                .select(CERTIFICATION.LAWYER_ID, APP_USER.NAME, CERTIFICATION.LSO_NUMBER, CERTIFICATION.CREATED_AT)
                .from(CERTIFICATION)
                .join(APP_USER)
                .on(APP_USER.ID.eq(CERTIFICATION.LAWYER_ID))
                .where(CERTIFICATION.ID.eq(certificationId))
                .fetchSingle { (lawyerId, lawyerName, lso, createdAt) ->
                    CertificationSummary(certificationId, lawyerId!!, lawyerName!!, lso!!, createdAt!!)
                }
        return CertifyResponse(draftId, version, submissionId, status.literal, certification)
    }
}
