package com.clientintake.coreapi.submission

import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.error.ErrorResponse
import com.clientintake.coreapi.intake.IntakeQuestion
import com.fasterxml.jackson.annotation.JsonInclude
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.QueryValue
import io.micronaut.json.tree.JsonNode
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

/** A queue row. Never carries answers or other intake content. Null fields are omitted. */
@Serdeable
data class SubmissionSummary(
    val id: UUID,
    /** The reference the client was given at intake (the submission ID). */
    val reference: UUID,
    val clientName: String,
    @field:Schema(type = "string", allowableValues = ["pi_motor_vehicle", "pi_slip_and_fall"])
    val matterType: String,
    @field:Schema(
        type = "string",
        allowableValues = ["new", "triage", "conflict_review", "authorized", "drafted", "certified", "declined"],
    )
    val status: String,
    @field:Schema(type = "string", allowableValues = ["pending", "clear", "review_needed", "resolved", "failed"])
    val conflictStatus: String,
    val conflictCheckedAt: OffsetDateTime?,
    /** True when the conflict list changed after the last completed conflict check: re-run it. */
    val recheckNeeded: Boolean,
    val assignedTo: UUID?,
    val assigneeName: String?,
    val createdAt: OffsetDateTime,
)

// Serde's default inclusion (NON_EMPTY) would drop empty lists; keep them, drop only nulls.
@Serdeable
@JsonInclude(JsonInclude.Include.NON_NULL)
data class SubmissionPage(
    /** Newest first. */
    val items: List<SubmissionSummary>,
    /** Pass as `cursor` for the next page. Omitted on the last page. */
    val nextCursor: String?,
)

@Serdeable
data class ClientInfo(
    val name: String,
    val email: String,
    val phone: String?,
)

/** Attachment metadata. Storage keys and URLs are never returned here. */
@Serdeable
data class AttachmentSummary(
    val id: UUID,
    val filename: String,
    @field:Schema(type = "string", allowableValues = ["application/pdf", "image/jpeg", "image/png"])
    val mime: String,
    val size: Long,
    /** `pending`, `clean`, `infected`, or `failed`. Only `clean` files can be opened. */
    @field:Schema(type = "string", allowableValues = ["pending", "clean", "infected", "failed"])
    val scanStatus: String,
    /** The form's attachment area it was uploaded in. Absent for files uploaded before categories (PRI-54). */
    @field:Schema(type = "string", allowableValues = ["police_report", "medical", "income", "photos"], nullable = true)
    val category: String?,
    val createdAt: OffsetDateTime,
)

/** The entry's current values, also once it is deleted from the list. Null fields are omitted. */
@Serdeable
data class ConflictRecordSummary(
    val id: UUID,
    val name: String,
    @field:Schema(
        type = "string",
        allowableValues = ["current_client", "former_client", "adverse_party", "related_party"],
    )
    val relationship: String,
    val fileNumber: String?,
    /** `open` or `closed`. */
    @field:Schema(type = "string", allowableValues = ["open", "closed"], nullable = true)
    val matterStatus: String?,
    val responsibleLawyer: String?,
)

@Serdeable
data class ConflictMatchSummary(
    val id: UUID,
    /** The name from the intake that matched. */
    val enteredName: String,
    @field:Schema(type = "string", allowableValues = ["name", "alias"])
    val matchedOn: String,
    /** `exact` or `possible`. */
    @field:Schema(type = "string", allowableValues = ["exact", "possible"])
    val risk: String,
    /** The conflict list entry it matched (it may since have been deleted from the list). */
    val record: ConflictRecordSummary,
    /** `no-conflict`, `consent`, or `decline`. Omitted until a lawyer resolves the match. */
    @field:Schema(type = "string", allowableValues = ["no-conflict", "consent", "decline"], nullable = true)
    val resolution: String?,
    val resolvedBy: UUID?,
    val resolvedAt: OffsetDateTime?,
    /** Set when a later conflict check no longer found this match. Current matches omit it. */
    val supersededAt: OffsetDateTime?,
    val createdAt: OffsetDateTime,
)

@Serdeable
data class AuthorizationSummary(
    val id: UUID,
    val lawyerId: UUID,
    val lawyerName: String,
    val lsoNumber: String,
    val createdAt: OffsetDateTime,
)

/** Draft metadata. The draft text is not part of the submission detail. */
@Serdeable
data class DraftSummary(
    val id: UUID,
    val version: Int,
    /** `queued`, `running`, `completed`, or `failed`. */
    @field:Schema(type = "string", allowableValues = ["queued", "running", "completed", "failed"])
    val status: String,
    /** Set when `status` is `failed`. */
    val errorCode: String?,
    val createdAt: OffsetDateTime,
    /** Set once a lawyer certifies this version. */
    val certifiedAt: OffsetDateTime?,
)

@Serdeable
@JsonInclude(JsonInclude.Include.NON_NULL)
data class SubmissionDetail(
    val id: UUID,
    val reference: UUID,
    @field:Schema(type = "string", allowableValues = ["pi_motor_vehicle", "pi_slip_and_fall"])
    val matterType: String,
    @field:Schema(
        type = "string",
        allowableValues = ["new", "triage", "conflict_review", "authorized", "drafted", "certified", "declined"],
    )
    val status: String,
    @field:Schema(type = "string", allowableValues = ["pending", "clear", "review_needed", "resolved", "failed"])
    val conflictStatus: String,
    val conflictCheckedAt: OffsetDateTime?,
    /**
     * True when the last completed conflict check had no other party's name to compare (no opposing parties, others
     * involved, or other driver's insurer), only the client's: a `clear` result then proves little. False before a
     * check completes. Information for the lawyer; it doesn't change `conflictStatus` or what may be authorized.
     */
    val conflictCheckNoOtherParties: Boolean,
    /** True when the conflict list changed after the last completed conflict check: re-run it. */
    val recheckNeeded: Boolean,
    val assignedTo: UUID?,
    val assigneeName: String?,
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
    val createdAt: OffsetDateTime,
    val client: ClientInfo,
    @field:Schema(type = "object", description = "Intake answers as submitted, by question key.")
    val answers: JsonNode,
    /** The questions the client was shown, in the order shown: the wording to label `answers` with. */
    val questions: List<IntakeQuestion>,
    val disclaimerAcknowledgedAt: OffsetDateTime,
    /** Oldest first. */
    val attachments: List<AttachmentSummary>,
    /** Oldest first, including superseded matches. */
    val conflictMatches: List<ConflictMatchSummary>,
    /** The latest lawyer authorization. Omitted when there is none. */
    val authorization: AuthorizationSummary?,
    /** Newest version first. */
    val drafts: List<DraftSummary>,
)

/** The firm portal's submission queue and detail view (LLD F4, F6, §9). Any signed-in firm user. */
@Controller("/submissions")
@Tag(name = "submissions")
@Secured(SecurityRule.IS_AUTHENTICATED)
@SecurityRequirement(name = "firebase")
@ApiResponse(
    responseCode = "401",
    description = "Missing or invalid token",
    content = [Content(schema = Schema(implementation = ErrorResponse::class))],
)
open class SubmissionController(
    private val queries: SubmissionQueries,
) {
    @Get
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(
        operationId = "listSubmissions",
        summary = "List the firm's submissions, newest first, with cursor pagination and optional filters.",
    )
    @ApiResponse(responseCode = "200", description = "A page of submissions")
    @ApiResponse(
        responseCode = "422",
        description = "`VALIDATION_FAILED`: a filter, `limit`, or `cursor` has an invalid value (an error per parameter)",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    open fun list(
        @Parameter(
            schema = Schema(allowableValues = ["new", "triage", "conflict_review", "authorized", "drafted", "certified", "declined"]),
        )
        @QueryValue status: String?,
        @Parameter(schema = Schema(allowableValues = ["pending", "clear", "review_needed", "resolved", "failed"]))
        @QueryValue conflictStatus: String?,
        @Parameter(schema = Schema(format = "uuid"), description = "Only submissions assigned to this user")
        @QueryValue assignedTo: String?,
        @Parameter(schema = Schema(allowableValues = ["pi_motor_vehicle", "pi_slip_and_fall"]))
        @QueryValue matterType: String?,
        @Parameter(schema = Schema(type = "integer", minimum = "1", maximum = "$MAX_PAGE_SIZE", defaultValue = "$DEFAULT_PAGE_SIZE"))
        @QueryValue limit: String?,
        @Parameter(description = "The `nextCursor` of the previous page")
        @QueryValue cursor: String?,
        user: CurrentUser,
    ): SubmissionPage = queries.list(user, SubmissionListQuery.parse(status, conflictStatus, assignedTo, matterType, limit, cursor))

    @Get("/{id}")
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(
        operationId = "getSubmission",
        summary = "Get a submission: client info, answers, attachments, conflict matches, authorization, and drafts.",
    )
    @ApiResponse(responseCode = "200", description = "The submission")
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
    open fun detail(
        @PathVariable id: UUID,
        user: CurrentUser,
    ): SubmissionDetail = queries.detail(user, id)
}
