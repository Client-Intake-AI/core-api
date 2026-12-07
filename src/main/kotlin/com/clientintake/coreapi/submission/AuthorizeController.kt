package com.clientintake.coreapi.submission

import com.clientintake.coreapi.audit.AuditActor
import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.db.jooq.tables.references.APP_USER
import com.clientintake.coreapi.db.jooq.tables.references.LAWYER_AUTHORIZATION
import com.clientintake.coreapi.error.ErrorResponse
import com.clientintake.coreapi.error.FieldError
import com.clientintake.coreapi.guard.GatedEndpoint
import com.clientintake.coreapi.guard.GatedEndpointGuard
import com.clientintake.coreapi.guard.GuardContext
import com.clientintake.coreapi.guard.Precondition
import com.clientintake.coreapi.guard.Preconditions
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
import java.util.UUID

@Serdeable
data class AuthorizeRequest(
    /** The lawyer's name, as confirmed in the portal (pre-filled from `GET /auth/me`). */
    val lawyerName: String?,
    /** Must match the LSO number on the signed-in lawyer's profile. */
    val lsoNumber: String?,
)

@Serdeable
data class AuthorizeResponse(
    val id: UUID,
    /** Always `authorized`. */
    val status: String,
    val authorization: AuthorizationSummary,
)

/**
 * The lawyer authorization gate before drafting (F7, LLD §8.4). Runs through [GatedEndpointGuard]: lawyers only,
 * `conflict_review` only, a completed conflict check with every current match resolved, and no `decline`.
 */
@Controller("/submissions")
@Tag(name = "submissions")
@Secured(SecurityRule.IS_AUTHENTICATED)
@SecurityRequirement(name = "firebase")
open class AuthorizeController(
    private val guard: GatedEndpointGuard,
    private val stateMachine: SubmissionStateMachine,
) {
    @Post("/{id}/authorize")
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(
        operationId = "authorizeSubmission",
        summary = "Authorize drafting. Records the authorization and moves the submission to `authorized`.",
    )
    @ApiResponse(responseCode = "200", description = "Authorized")
    @ApiResponse(
        responseCode = "401",
        description = "Missing or invalid token",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "403",
        description = "Not a lawyer, or the submission belongs to another firm",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "404",
        description = "No such submission",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "409",
        description =
            "`INVALID_STATE`: the submission isn't in `conflict_review`. `MATTER_DECLINED`: a match was resolved as " +
                "`decline`.",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "422",
        description =
            "`PRECONDITION_FAILED`: the conflict check is `pending` or `failed` (`conflictStatus`), a match is " +
                "unresolved (`conflictMatches`), or `lawyerName` or `lsoNumber` is missing or the LSO number doesn't " +
                "match your profile",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    open fun authorize(
        @PathVariable id: UUID,
        @Body body: AuthorizeRequest,
        user: CurrentUser,
    ): AuthorizeResponse {
        val preconditions = listOf(lawyerNamePresent(body.lawyerName), Preconditions.lsoNumberMatches(body.lsoNumber))
        return guard.run(user, GatedEndpoint.AUTHORIZE, id, preconditions) { ctx -> authorize(ctx) }
    }

    // The LSO number stored is the profile's, which the guard has just checked the submitted one against.
    private fun authorize(ctx: GuardContext): AuthorizeResponse {
        val submissionId = ctx.submission.id!!
        val authorizationId =
            ctx.tx
                .insertInto(LAWYER_AUTHORIZATION)
                .set(LAWYER_AUTHORIZATION.SUBMISSION_ID, submissionId)
                .set(LAWYER_AUTHORIZATION.LAWYER_ID, ctx.user.id)
                .set(LAWYER_AUTHORIZATION.LSO_NUMBER, ctx.user.lsoNumber!!)
                .returningResult(LAWYER_AUTHORIZATION.ID)
                .fetchSingle()
                .value1()!!
        val status =
            stateMachine.apply(
                ctx.tx,
                AuditActor(ctx.user.firmId, ctx.user.id),
                submissionId,
                SubmissionEvent.AUTHORIZE,
                mapOf("authorizationId" to authorizationId),
            )
        val authorization =
            ctx.tx
                .select(LAWYER_AUTHORIZATION.LAWYER_ID, APP_USER.NAME, LAWYER_AUTHORIZATION.LSO_NUMBER, LAWYER_AUTHORIZATION.CREATED_AT)
                .from(LAWYER_AUTHORIZATION)
                .join(APP_USER)
                .on(APP_USER.ID.eq(LAWYER_AUTHORIZATION.LAWYER_ID))
                .where(LAWYER_AUTHORIZATION.ID.eq(authorizationId))
                .fetchSingle { (lawyerId, lawyerName, lso, createdAt) ->
                    AuthorizationSummary(authorizationId, lawyerId!!, lawyerName!!, lso!!, createdAt!!)
                }
        return AuthorizeResponse(submissionId, status.literal, authorization)
    }

    // Presence only, as in LLD §9.1: the name isn't stored, the response and detail show the profile's.
    private fun lawyerNamePresent(lawyerName: String?) =
        Precondition {
            if (lawyerName.isNullOrBlank()) listOf(FieldError("lawyerName", "is required")) else emptyList()
        }
}
