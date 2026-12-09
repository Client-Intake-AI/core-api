package com.clientintake.coreapi.users

import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.error.ErrorResponse
import com.clientintake.coreapi.submission.DEFAULT_PAGE_SIZE
import com.clientintake.coreapi.submission.MAX_PAGE_SIZE
import com.fasterxml.jackson.annotation.JsonInclude
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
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

/** The firm's users, for picking an assignee (PRI-52). Any signed-in firm user. */
@Controller("/users")
@Tag(name = "users")
@Secured(SecurityRule.IS_AUTHENTICATED)
@SecurityRequirement(name = "firebase")
open class UserController(
    private val users: UserList,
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
}
