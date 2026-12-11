package com.clientintake.coreapi.submission

import com.clientintake.coreapi.audit.AuditActor
import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.auth.fetchFirmOwned
import com.clientintake.coreapi.db.jooq.enums.DeclineReason
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.error.ApiException
import com.clientintake.coreapi.error.ErrorResponse
import com.clientintake.coreapi.error.FieldError
import io.micronaut.http.HttpStatus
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
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.util.UUID

@Serdeable
data class AssignRequest(
    /** An active user in the signed-in user's firm. */
    @field:NotNull val userId: UUID?,
)

@Serdeable
data class DeclineRequest(
    @field:Schema(
        type = "string",
        allowableValues = [
            "conflict_of_interest", "outside_practice_area", "limitation_period_expired",
            "insufficient_merit", "duplicate_submission", "other",
        ],
    )
    @field:NotBlank
    val reasonCode: String?,
)

@Serdeable
data class TriageResponse(
    val id: UUID,
    /** The submission status after the action, e.g. `triage`. */
    @field:Schema(
        type = "string",
        allowableValues = ["new", "triage", "conflict_review", "authorized", "drafted", "certified", "declined"],
    )
    val status: String,
    val assignedTo: UUID?,
    /** Set only when `status` is `declined`. */
    @field:Schema(
        type = "string",
        allowableValues = [
            "conflict_of_interest", "outside_practice_area", "limitation_period_expired", "insufficient_merit",
            "duplicate_submission", "other",
        ],
        nullable = true,
    )
    val declineReason: String?,
)

/**
 * Triage actions (LLD F5): assign, accept, decline. Any signed-in firm user may use them. Status changes go through
 * [SubmissionStateMachine], which also writes the audit event.
 */
@Controller("/submissions")
@Tag(name = "submissions")
@Secured(SecurityRule.IS_AUTHENTICATED)
@SecurityRequirement(name = "firebase")
@ApiResponse(
    responseCode = "401",
    description = "Missing or invalid token",
    content = [Content(schema = Schema(implementation = ErrorResponse::class))],
)
@ApiResponse(
    responseCode = "403",
    description = "The submission belongs to another firm",
    content = [Content(schema = Schema(implementation = ErrorResponse::class))],
)
@ApiResponse(
    responseCode = "404",
    description = "No such submission",
    content = [Content(schema = Schema(implementation = ErrorResponse::class))],
)
@ApiResponse(
    responseCode = "409",
    description = "`INVALID_STATE`: the submission's status doesn't allow this action",
    content = [Content(schema = Schema(implementation = ErrorResponse::class))],
)
open class TriageController(
    private val dsl: DSLContext,
    private val stateMachine: SubmissionStateMachine,
) {
    @Post("/{id}/assign")
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(summary = "Assign a firm user. Moves `new` to `triage`; re-assigning in `triage` is allowed.")
    @ApiResponse(responseCode = "200", description = "Assigned")
    @ApiResponse(
        responseCode = "422",
        description = "`VALIDATION_FAILED`: `userId` missing, or not an active user in your firm",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    open fun assign(
        @PathVariable id: UUID,
        @Valid @Body body: AssignRequest,
        user: CurrentUser,
    ): TriageResponse = inTransaction(id, user) { tx -> stateMachine.assign(tx, user.actor(), id, body.userId!!) }

    @Post("/{id}/accept")
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(summary = "Accept a submission in `triage`, moving it to `conflict_review`.")
    @ApiResponse(responseCode = "200", description = "Accepted")
    open fun accept(
        @PathVariable id: UUID,
        user: CurrentUser,
    ): TriageResponse = inTransaction(id, user) { tx -> stateMachine.apply(tx, user.actor(), id, SubmissionEvent.ACCEPT) }

    @Post("/{id}/decline")
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(summary = "Decline a submission in `new`, `triage`, or `conflict_review`, with a reason code.")
    @ApiResponse(responseCode = "200", description = "Declined")
    @ApiResponse(
        responseCode = "422",
        description = "`VALIDATION_FAILED`: `reasonCode` missing or not a known code",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    open fun decline(
        @PathVariable id: UUID,
        @Valid @Body body: DeclineRequest,
        user: CurrentUser,
    ): TriageResponse = inTransaction(id, user) { tx -> stateMachine.decline(tx, user.actor(), id, parseDeclineReason(body.reasonCode!!)) }

    /** Checks firm ownership (404, 403), runs [action] in one transaction, and returns the submission's new state. */
    private fun inTransaction(
        id: UUID,
        user: CurrentUser,
        action: (DSLContext) -> Unit,
    ): TriageResponse =
        dsl.transactionResult { cfg ->
            val tx = DSL.using(cfg)
            tx.fetchFirmOwned(SUBMISSION, SUBMISSION.ID, SUBMISSION.FIRM_ID, id, user)
            action(tx)
            tx
                .select(SUBMISSION.STATUS, SUBMISSION.ASSIGNED_TO, SUBMISSION.DECLINE_REASON)
                .from(SUBMISSION)
                .where(SUBMISSION.ID.eq(id))
                .fetchSingle { (status, assignedTo, declineReason) ->
                    TriageResponse(id, status!!.literal, assignedTo, declineReason?.literal)
                }
        }

    // The submitted value is never echoed back: the error names the field and the allowed codes only.
    private fun parseDeclineReason(code: String): DeclineReason =
        DeclineReason.entries.firstOrNull { it.literal == code }
            ?: throw ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY,
                "VALIDATION_FAILED",
                "Request validation failed",
                listOf(FieldError("reasonCode", "must be one of ${DeclineReason.entries.joinToString { it.literal }}")),
            )

    private fun CurrentUser.actor() = AuditActor(firmId, id)
}
