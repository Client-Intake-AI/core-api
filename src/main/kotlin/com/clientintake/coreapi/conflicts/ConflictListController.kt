package com.clientintake.coreapi.conflicts

import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.error.ErrorResponse
import com.clientintake.coreapi.submission.DEFAULT_PAGE_SIZE
import com.clientintake.coreapi.submission.MAX_PAGE_SIZE
import com.fasterxml.jackson.annotation.JsonInclude
import io.micronaut.http.HttpStatus
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Delete
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.Patch
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.Post
import io.micronaut.http.annotation.QueryValue
import io.micronaut.http.annotation.Status
import io.micronaut.json.tree.JsonNode
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.micronaut.security.annotation.Secured
import io.micronaut.security.rules.SecurityRule
import io.micronaut.serde.annotation.Serdeable
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.ArraySchema
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.parameters.RequestBody
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

// Documentation only: bodies are read as JSON by applyConflictRecordBody, so a PATCH can tell an absent field from null.
@Schema(
    name = "ConflictRecordRequest",
    description =
        "A conflict list entry. On PATCH, absent fields are unchanged and `null` clears an optional field. " +
            "Unknown fields are refused.",
)
data class ConflictRecordRequestDoc(
    @field:Schema(description = "Full legal name of the person or organization. Required on POST.", maxLength = MAX_NAME_LENGTH)
    val name: String?,
    @field:Schema(type = "string", allowableValues = ["individual", "organization"], nullable = true)
    val entityType: String?,
    @field:Schema(
        type = "string",
        description = "Required on POST.",
        allowableValues = ["current_client", "former_client", "adverse_party", "related_party"],
    )
    val relationship: String?,
    @field:Schema(description = "The firm's file number or matter name", nullable = true, maxLength = 100)
    val fileNumber: String?,
    @field:Schema(type = "string", allowableValues = ["open", "closed"], nullable = true)
    val matterStatus: String?,
    @field:Schema(type = "string", format = "date", nullable = true)
    val dateOpened: String?,
    @field:Schema(type = "string", format = "date", nullable = true, description = "Not before `dateOpened`")
    val dateClosed: String?,
    @field:Schema(nullable = true, maxLength = 200)
    val responsibleLawyer: String?,
    @field:ArraySchema(
        arraySchema = Schema(description = "Aliases, former names, trade names. `null` clears them.", nullable = true),
        maxItems = MAX_ALIASES,
    )
    val aliases: List<String>?,
    @field:Schema(nullable = true, maxLength = 4000)
    val notes: String?,
)

/** A conflict list entry. Null fields are omitted; `aliases` is always present. */
@Serdeable
@JsonInclude(JsonInclude.Include.NON_NULL)
data class ConflictRecordView(
    val id: UUID,
    val name: String,
    /** `individual` or `organization`. */
    @field:Schema(type = "string", allowableValues = ["individual", "organization"], nullable = true)
    val entityType: String?,
    /** `current_client`, `former_client`, `adverse_party`, or `related_party`. */
    @field:Schema(
        type = "string",
        allowableValues = ["current_client", "former_client", "adverse_party", "related_party"],
    )
    val relationship: String,
    val fileNumber: String?,
    /** `open` or `closed`. */
    @field:Schema(type = "string", allowableValues = ["open", "closed"], nullable = true)
    val matterStatus: String?,
    val dateOpened: LocalDate?,
    val dateClosed: LocalDate?,
    val responsibleLawyer: String?,
    val aliases: List<String>,
    val notes: String?,
    /** The Excel import that last wrote this entry (PRI-24). */
    val importId: UUID?,
    val createdBy: UUID,
    val createdAt: OffsetDateTime,
    val updatedBy: UUID?,
    val updatedAt: OffsetDateTime,
    /** Set once deleted. Deleted entries are kept but never matched. */
    val deletedAt: OffsetDateTime?,
) {
    // Never print client data, even by accident (CLAUDE.md rule 1).
    override fun toString() = "ConflictRecordView(id=$id)"
}

@Serdeable
@JsonInclude(JsonInclude.Include.NON_NULL)
data class ConflictRecordPage(
    /** By name, case-insensitive. */
    val items: List<ConflictRecordView>,
    /** Pass as `cursor` for the next page. Omitted on the last page. */
    val nextCursor: String?,
)

/**
 * Conflict list management (LLD F10, §8.5). Any signed-in firm user, for now (open decision, LLD §13). Changes are
 * audited and mark earlier conflict checks as "re-check needed"; they don't re-run checks.
 */
@Controller("/conflicts")
@Tag(name = "conflicts")
@Secured(SecurityRule.IS_AUTHENTICATED)
@SecurityRequirement(name = "firebase")
@ApiResponse(
    responseCode = "401",
    description = "Missing or invalid token",
    content = [Content(schema = Schema(implementation = ErrorResponse::class))],
)
open class ConflictListController(
    private val conflicts: ConflictList,
) {
    @Get
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(
        operationId = "listConflictRecords",
        summary = "List the firm's conflict entries by name, with search, filters, and cursor pagination.",
    )
    @ApiResponse(responseCode = "200", description = "A page of entries")
    @ApiResponse(
        responseCode = "422",
        description = "`VALIDATION_FAILED`: a parameter has an invalid value (an error per parameter)",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    open fun list(
        @Parameter(description = "Part of a name or alias, case-insensitive", schema = Schema(maxLength = 200))
        @QueryValue q: String?,
        @Parameter(schema = Schema(allowableValues = ["current_client", "former_client", "adverse_party", "related_party"]))
        @QueryValue relationship: String?,
        @Parameter(schema = Schema(allowableValues = ["open", "closed"]))
        @QueryValue matterStatus: String?,
        @Parameter(description = "Include deleted entries", schema = Schema(type = "boolean", defaultValue = "false"))
        @QueryValue includeDeleted: String?,
        @Parameter(schema = Schema(type = "integer", minimum = "1", maximum = "$MAX_PAGE_SIZE", defaultValue = "$DEFAULT_PAGE_SIZE"))
        @QueryValue limit: String?,
        @Parameter(description = "The `nextCursor` of the previous page")
        @QueryValue cursor: String?,
        user: CurrentUser,
    ): ConflictRecordPage = conflicts.list(user, ConflictListQuery.parse(q, relationship, matterStatus, includeDeleted, limit, cursor))

    @Post
    @Status(HttpStatus.CREATED)
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(operationId = "createConflictRecord", summary = "Add an entry to the conflict list.")
    @RequestBody(required = true, content = [Content(schema = Schema(implementation = ConflictRecordRequestDoc::class))])
    @ApiResponse(responseCode = "201", description = "The new entry")
    @ApiResponse(
        responseCode = "400",
        description = "The body is not a JSON object",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "409",
        description = "`DUPLICATE_ENTRY`: an active entry has the same name, relationship, and file number",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "422",
        description = "`VALIDATION_FAILED`, with an error per field",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    open fun create(
        @Body body: JsonNode,
        user: CurrentUser,
    ): ConflictRecordView = conflicts.create(user, body)

    @Patch("/{id}")
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(
        operationId = "updateConflictRecord",
        summary = "Edit an entry. Absent fields are unchanged; `null` clears an optional field.",
    )
    @RequestBody(required = true, content = [Content(schema = Schema(implementation = ConflictRecordRequestDoc::class))])
    @ApiResponse(responseCode = "200", description = "The entry after the edit")
    @ApiResponse(
        responseCode = "400",
        description = "The body is not a JSON object",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "403",
        description = "The entry belongs to another firm",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "404",
        description = "No such entry",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "409",
        description = "`DUPLICATE_ENTRY` (see POST), or `INVALID_STATE`: the entry is deleted",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "422",
        description = "`VALIDATION_FAILED`, with an error per field",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    open fun update(
        @PathVariable id: UUID,
        @Body body: JsonNode,
        user: CurrentUser,
    ): ConflictRecordView = conflicts.update(user, id, body)

    @Delete("/{id}")
    @Status(HttpStatus.NO_CONTENT)
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(
        operationId = "deleteConflictRecord",
        summary = "Soft-delete an entry: it is kept for audit but no longer matched. Deleting it again does nothing.",
    )
    @ApiResponse(responseCode = "204", description = "Deleted (or already deleted)")
    @ApiResponse(
        responseCode = "403",
        description = "The entry belongs to another firm",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "404",
        description = "No such entry",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    open fun delete(
        @PathVariable id: UUID,
        user: CurrentUser,
    ) = conflicts.delete(user, id)
}
