package com.clientintake.coreapi.drafting

import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.error.ErrorResponse
import com.clientintake.coreapi.guard.GatedEndpoint
import com.clientintake.coreapi.guard.GatedEndpointGuard
import com.clientintake.coreapi.submission.DEFAULT_PAGE_SIZE
import com.clientintake.coreapi.submission.DraftSummary
import com.clientintake.coreapi.submission.MAX_PAGE_SIZE
import com.fasterxml.jackson.annotation.JsonInclude
import io.micronaut.http.HttpStatus
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.Post
import io.micronaut.http.annotation.QueryValue
import io.micronaut.http.annotation.Status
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
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.time.OffsetDateTime
import java.util.UUID

@Serdeable
data class DraftRequest(
    /** The city where the plaintiff proposes the action be tried. Omitted or blank: `[CITY]` in the draft. */
    @field:Size(max = 100)
    val placeOfTrial: String?,
    /** Rule 76 simplified procedure. Required: the lawyer chooses each time (no default, LLD §13). */
    @field:NotNull
    val simplified: Boolean?,
) {
    override fun toString() = "DraftRequest(simplified=$simplified)"
}

@Serdeable
data class DraftAccepted(
    /** The queued draft. If one was already queued or running, it is that draft. */
    val draftId: UUID,
    val version: Int,
)

/** One draft version with its output. */
@Serdeable
@JsonInclude(JsonInclude.Include.NON_NULL)
data class DraftDetail(
    val id: UUID,
    val submissionId: UUID,
    val version: Int,
    /** `queued`, `running`, `completed`, or `failed`. */
    @field:Schema(type = "string", allowableValues = ["queued", "running", "completed", "failed"])
    val status: String,
    /** Set when `status` is `failed`, e.g. `TIMEOUT`, `INVALID_OUTPUT`, `TEMPLATE_NOT_APPROVED`. */
    val errorCode: String?,
    val placeOfTrial: String?,
    val simplified: Boolean,
    /** The model that wrote the analysis, as served. Set once completed. */
    val model: String?,
    /** The provider that served the model, when the server reported it. */
    val provider: String?,
    val promptVersion: String?,
    val templateVersion: String?,
    val createdAt: OffsetDateTime,
    /** Set once a lawyer certifies this version. */
    val certifiedAt: OffsetDateTime?,
    /** The validated model analysis. Set once completed. */
    val analysis: DraftAnalysis?,
    /** The facts still to obtain from the client (the analysis's gaps). Each is a bracketed placeholder in `body`. */
    val factsToObtain: List<String>?,
    /** The Form 14A text, headed by a DRAFT label until certified. Set once completed. */
    val body: String?,
)

@Serdeable
@JsonInclude(JsonInclude.Include.NON_NULL)
data class DraftPage(
    val items: List<DraftSummary>,
    /** Omitted on the last page. */
    val nextCursor: String?,
)

/**
 * Draft Statement of Claim generation and reading (F8, LLD §8.3, §9). Any signed-in firm user; requesting a draft
 * runs through [GatedEndpointGuard] (`authorized` or `drafted`, an authorization exists, no `decline`).
 */
@Controller
@Tag(name = "drafts")
@Secured(SecurityRule.IS_AUTHENTICATED)
@SecurityRequirement(name = "firebase")
@ApiResponse(
    responseCode = "401",
    description = "Missing or invalid token",
    content = [Content(schema = Schema(implementation = ErrorResponse::class))],
)
open class DraftController(
    private val guard: GatedEndpointGuard,
    private val drafts: DraftQueries,
) {
    @Post("/submissions/{id}/draft")
    @Status(HttpStatus.ACCEPTED)
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(
        operationId = "requestDraft",
        summary =
            "Start generating a draft Statement of Claim. Creates the next version as `queued` and returns at once; " +
                "poll `GET /drafts/{id}`. If a draft is already queued or running, returns it instead.",
    )
    @ApiResponse(responseCode = "202", description = "Draft queued")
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
        description =
            "`INVALID_STATE`: the submission isn't `authorized` or `drafted`. `MATTER_DECLINED`: a match was resolved " +
                "as `decline`.",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "422",
        description =
            "`VALIDATION_FAILED`: `simplified` is missing or `placeOfTrial` is too long. `PRECONDITION_FAILED`: no " +
                "lawyer has authorized the submission (`authorization`).",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    open fun requestDraft(
        @PathVariable id: UUID,
        @Valid @Body body: DraftRequest,
        user: CurrentUser,
    ): DraftAccepted = guard.run(user, GatedEndpoint.DRAFT, id) { ctx -> drafts.request(ctx, body.placeOfTrial, body.simplified!!) }

    @Get("/submissions/{id}/drafts")
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(operationId = "listDrafts", summary = "List a submission's draft versions, newest first. Metadata only.")
    @ApiResponse(responseCode = "200", description = "A page of draft versions")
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
        responseCode = "422",
        description = "`VALIDATION_FAILED`: `limit` or `cursor` has an invalid value",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    open fun list(
        @PathVariable id: UUID,
        @Parameter(schema = Schema(type = "integer", minimum = "1", maximum = "$MAX_PAGE_SIZE", defaultValue = "$DEFAULT_PAGE_SIZE"))
        @QueryValue limit: String?,
        @Parameter(description = "The `nextCursor` of the previous page")
        @QueryValue cursor: String?,
        user: CurrentUser,
    ): DraftPage = drafts.list(user, id, DraftListQuery.parse(limit, cursor))

    @Get("/drafts/{id}")
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(
        operationId = "getDraft",
        summary = "Get a draft: status, the analysis with its facts to obtain, and the body labelled DRAFT.",
    )
    @ApiResponse(responseCode = "200", description = "The draft")
    @ApiResponse(
        responseCode = "403",
        description = "The draft belongs to another firm",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "404",
        description = "No such draft",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    open fun get(
        @PathVariable id: UUID,
        user: CurrentUser,
    ): DraftDetail = drafts.detail(user, id)
}
