package com.clientintake.coreapi.conflicts

import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.error.ApiException
import com.clientintake.coreapi.error.ErrorResponse
import com.clientintake.coreapi.error.FieldError
import com.fasterxml.jackson.annotation.JsonInclude
import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.MediaType
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.Part
import io.micronaut.http.annotation.Post
import io.micronaut.http.annotation.QueryValue
import io.micronaut.http.multipart.CompletedFileUpload
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.micronaut.security.annotation.Secured
import io.micronaut.security.rules.SecurityRule
import io.micronaut.serde.annotation.Serdeable
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.headers.Header
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.parameters.RequestBody
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.time.OffsetDateTime
import java.util.UUID

/** A row's outcome. Null fields are omitted. */
@Serdeable
@JsonInclude(JsonInclude.Include.NON_NULL)
data class ConflictImportRowView(
    /** The spreadsheet row number (the header is row 1). */
    val row: Int,
    /** `add`, `update`, `unchanged`, or `error`. */
    @field:Schema(type = "string", allowableValues = ["add", "update", "unchanged", "error"])
    val outcome: String,
    /** The row's Name cell, as given. */
    val name: String?,
    /** The matched entry (update, unchanged), or on commit the added one. */
    val recordId: UUID?,
    /** Update only: the fields that change, by JSON name (as in `ConflictRecordRequest`). */
    val changedFields: List<String>?,
    /** Error only: one per column (`field` is the column header). Skipped on commit. */
    val errors: List<FieldError>?,
) {
    // The name is client data (CLAUDE.md rule 1).
    override fun toString() = "ConflictImportRowView(row=$row, outcome=$outcome)"
}

/** Rows per outcome. */
@Serdeable
data class ConflictImportSummary(
    val add: Int,
    val update: Int,
    val unchanged: Int,
    val error: Int,
)

/** A preview (`expiresAt` set) or a commit (`importId` set). Null fields are omitted. */
@Serdeable
@JsonInclude(JsonInclude.Include.NON_NULL)
data class ConflictImportResponse(
    /** Send with the same file to commit (`mode=commit`). */
    val previewToken: UUID,
    /** Preview only: commit before this. */
    val expiresAt: OffsetDateTime? = null,
    /** Commit only: the `conflict_import` record. */
    val importId: UUID? = null,
    val summary: ConflictImportSummary,
    /** Every non-blank row, in file order. */
    val rows: List<ConflictImportRowView>,
) {
    override fun toString() = "ConflictImportResponse(previewToken=$previewToken, importId=$importId, summary=$summary)"
}

// Documentation only: the multipart parts are bound by name.
@Schema(name = "ConflictImportRequest")
data class ConflictImportRequestDoc(
    @field:Schema(
        type = "string",
        format = "binary",
        description = "The .xlsx or .csv file (UTF-8). Commit sends the previewed file again.",
    )
    val file: String,
    @field:Schema(type = "string", format = "uuid", description = "Commit only: the preview's `previewToken`.")
    val previewToken: String?,
)

/**
 * Conflict list import from a spreadsheet (PRI-24, F13, LLD §8.5): the template, then preview and commit. Only
 * [CONFLICT_LIST_EDITOR_ROLES] may import (all firm users, for now). An import adds and updates entries, never deletes
 * them, and doesn't re-run conflict checks.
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
open class ConflictImportController(
    private val imports: ConflictImport,
    private val settings: ConflictImportSettings,
) {
    @Get("/template")
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(
        operationId = "downloadConflictImportTemplate",
        summary = "Download the import template: the columns, an example row, and dropdowns for the choice columns.",
    )
    @ApiResponse(
        responseCode = "200",
        description = "The template",
        content = [Content(mediaType = XLSX_CONTENT_TYPE, schema = Schema(type = "string", format = "binary"))],
        headers = [
            Header(
                name = HttpHeaders.CONTENT_DISPOSITION,
                description = "`attachment; filename=\"$TEMPLATE_FILENAME\"`",
                schema = Schema(type = "string"),
            ),
        ],
    )
    open fun template(): HttpResponse<ByteArray> =
        HttpResponse
            .ok(conflictImportTemplate(settings.maxRows))
            .contentType(XLSX_CONTENT_TYPE)
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"$TEMPLATE_FILENAME\"")

    @Post("/import", consumes = [MediaType.MULTIPART_FORM_DATA])
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(
        operationId = "importConflictRecords",
        summary =
            "Import entries from an .xlsx or .csv file. `mode=preview` returns each row's outcome and a preview token " +
                "and writes nothing. `mode=commit` with the token and the same file applies the preview in one " +
                "transaction; error rows are skipped and counted as failed.",
    )
    @RequestBody(
        required = true,
        content = [Content(mediaType = MediaType.MULTIPART_FORM_DATA, schema = Schema(implementation = ConflictImportRequestDoc::class))],
    )
    @ApiResponse(responseCode = "200", description = "The outcome of every row (on commit, what was applied)")
    @ApiResponse(
        responseCode = "403",
        description = "Your role can't import, or the preview belongs to another firm or user",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "404",
        description = "No such preview",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "409",
        description =
            "Commit only, preview again: `PREVIEW_USED` (already committed), `PREVIEW_EXPIRED`, or `LIST_CHANGED` " +
                "(the conflict list changed after the preview)",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "413",
        description = "The file is larger than `CONFLICT_IMPORT_MAX_FILE_SIZE`",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "422",
        description =
            "`INVALID_FILE`: nothing can be imported (not .xlsx or .csv, unreadable, missing required columns as " +
                "`fields`, a repeated column, no rows, too many rows). `VALIDATION_FAILED`: a bad `mode`, a missing " +
                "`file` or `previewToken`, or a commit file that isn't the previewed one",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    open fun import(
        @Parameter(required = true, schema = Schema(allowableValues = ["preview", "commit"]))
        @QueryValue mode: String?,
        @Part("file") file: CompletedFileUpload?,
        @Part("previewToken") previewToken: String?,
        user: CurrentUser,
    ): ConflictImportResponse {
        user.requireAnyRole(CONFLICT_LIST_EDITOR_ROLES)
        val errors = mutableListOf<FieldError>()
        if (mode != "preview" && mode != "commit") errors += FieldError("mode", "must be preview or commit")
        if (file == null) errors += FieldError("file", "is required")
        val token =
            if (mode != "commit") {
                null
            } else if (previewToken.isNullOrBlank()) {
                null.also { errors += FieldError("previewToken", "is required to commit") }
            } else {
                runCatching { UUID.fromString(previewToken.trim()) }.getOrNull()
                    ?: null.also { errors += FieldError("previewToken", "must be a previewToken returned by a preview") }
            }
        if (errors.isNotEmpty()) {
            throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "Request validation failed", errors)
        }
        val upload = ImportUpload(file!!.filename, file.bytes)
        return if (token == null) imports.preview(user, upload) else imports.commit(user, upload, token)
    }
}
