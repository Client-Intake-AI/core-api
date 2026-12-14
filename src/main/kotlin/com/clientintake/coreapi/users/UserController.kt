package com.clientintake.coreapi.users

import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.error.ErrorResponse
import com.clientintake.coreapi.submission.DEFAULT_PAGE_SIZE
import com.clientintake.coreapi.submission.MAX_PAGE_SIZE
import com.fasterxml.jackson.annotation.JsonInclude
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.Post
import io.micronaut.http.annotation.QueryValue
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.micronaut.security.annotation.Secured
import io.micronaut.security.rules.SecurityRule
import io.micronaut.serde.annotation.Serdeable
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.time.OffsetDateTime
import java.util.UUID

/** A firm user, as the assignment picker shows it. Email and LSO number are left out: the picker doesn't need them. */
@Serdeable
data class FirmUserView(
    /** Pass as `userId` to `POST /submissions/:id/assign`. */
    val id: UUID,
    val name: String,
    /** `lawyer` or `staff`. */
    @field:Schema(allowableValues = ["lawyer", "staff"])
    val role: String,
)

@Serdeable
@JsonInclude(JsonInclude.Include.NON_NULL)
data class FirmUserPage(
    /** By name, case-insensitive, then ID. */
    val items: List<FirmUserView>,
    /** Pass as `cursor` for the next page. Omitted on the last page. */
    val nextCursor: String?,
)

/** A self sign-up awaiting a lawyer's approval (PRI-63). */
@Serdeable
data class PendingUserView(
    val id: UUID,
    val name: String,
    val email: String,
    val registeredAt: OffsetDateTime,
)

@Serdeable
@JsonInclude(JsonInclude.Include.NON_NULL)
data class PendingUserPage(
    /** Oldest registration first. */
    val items: List<PendingUserView>,
    /** Pass as `cursor` for the next page. Omitted on the last page. */
    val nextCursor: String?,
)

@Serdeable
data class ApproveRequest(
    @field:Schema(type = "string", allowableValues = ["lawyer", "staff"])
    val role: String?,
    /** Required for a lawyer (trimmed, not blank); ignored for staff. */
    val lsoNumber: String?,
)

@Serdeable
data class ApprovedUserView(
    val id: UUID,
    val name: String,
    @field:Schema(type = "string", allowableValues = ["lawyer", "staff"])
    val role: String,
    /** Set for a lawyer; omitted for staff. */
    val lsoNumber: String?,
)

@Serdeable
data class RejectedUserView(
    val id: UUID,
    /** Always `rejected`. */
    @field:Schema(type = "string", allowableValues = ["rejected"])
    val status: String,
)

/** The firm's users, for picking an assignee (PRI-52), and the lawyer's review of self sign-ups (PRI-63). */
@Controller("/users")
@Tag(name = "users")
@Secured(SecurityRule.IS_AUTHENTICATED)
@SecurityRequirement(name = "firebase")
open class UserController(
    private val users: UserList,
    private val approval: UserApproval,
) {
    @Get
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(
        operationId = "listUsers",
        summary =
            "List the signed-in user's firm's active users by name, with cursor pagination. " +
                "Every user listed can be assigned with POST /submissions/{id}/assign.",
    )
    @ApiResponse(responseCode = "200", description = "A page of users")
    @ApiResponse(
        responseCode = "401",
        description = "Missing or invalid token",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "422",
        description = "`VALIDATION_FAILED`: a parameter has an invalid value (an error per parameter)",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    open fun list(
        @Parameter(schema = Schema(type = "integer", minimum = "1", maximum = "$MAX_PAGE_SIZE", defaultValue = "$DEFAULT_PAGE_SIZE"))
        @QueryValue limit: String?,
        @Parameter(description = "The `nextCursor` of the previous page")
        @QueryValue cursor: String?,
        user: CurrentUser,
    ): FirmUserPage = users.list(user, UserListQuery.parse(limit, cursor))

    @Get("/pending")
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(
        operationId = "listPendingUsers",
        summary =
            "List the signed-in lawyer's firm's pending sign-ups, oldest first, with cursor pagination. Lawyers only.",
    )
    @ApiResponse(responseCode = "200", description = "A page of pending users")
    @ApiResponse(
        responseCode = "401",
        description = "Missing or invalid token",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "403",
        description = "`FORBIDDEN`: not a lawyer",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "422",
        description = "`VALIDATION_FAILED`: a parameter has an invalid value (an error per parameter)",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    open fun pending(
        @Parameter(schema = Schema(type = "integer", minimum = "1", maximum = "$MAX_PAGE_SIZE", defaultValue = "$DEFAULT_PAGE_SIZE"))
        @QueryValue limit: String?,
        @Parameter(description = "The `nextCursor` of the previous page")
        @QueryValue cursor: String?,
        user: CurrentUser,
    ): PendingUserPage = approval.pending(user, UserListQuery.parse(limit, cursor))

    @Post("/{id}/approve")
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(
        operationId = "approveUser",
        summary =
            "Approve a pending sign-up as lawyer (with their LSO number) or staff, and mark their sign-in email verified. " +
                "Lawyers only; no LSO number check for the approving lawyer.",
    )
    @ApiResponse(responseCode = "200", description = "The user is active")
    @ApiResponse(
        responseCode = "401",
        description = "Missing or invalid token",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "403",
        description = "`FORBIDDEN`: not a lawyer, or the user belongs to another firm",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "404",
        description = "`NOT_FOUND`: no such user",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "409",
        description = "`INVALID_STATE`: the user isn't pending (this includes yourself)",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "422",
        description = "`VALIDATION_FAILED`: `role` is not lawyer or staff, or `lsoNumber` is missing for a lawyer",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "502",
        description = "`IDENTITY_UPDATE_FAILED`: the sign-in account couldn't be updated; nothing was saved, try again",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    open fun approve(
        @PathVariable id: UUID,
        @Body body: ApproveRequest,
        user: CurrentUser,
    ): ApprovedUserView = approval.approve(user, id, body)

    @Post("/{id}/reject")
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(
        operationId = "rejectUser",
        summary =
            "Reject a pending sign-up: it stays rejected (never deleted), and its sign-in account is disabled and signed " +
                "out. Rejecting an already rejected user retries only the sign-in account step. Lawyers only.",
    )
    @ApiResponse(responseCode = "200", description = "The user is rejected")
    @ApiResponse(
        responseCode = "401",
        description = "Missing or invalid token",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "403",
        description = "`FORBIDDEN`: not a lawyer, or the user belongs to another firm",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "404",
        description = "`NOT_FOUND`: no such user",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "409",
        description = "`INVALID_STATE`: the user is active (this includes yourself)",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "502",
        description = "`IDENTITY_UPDATE_FAILED`: the user is rejected, but the sign-in account couldn't be disabled; retry the reject",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    open fun reject(
        @PathVariable id: UUID,
        user: CurrentUser,
    ): RejectedUserView = approval.reject(user, id)
}
