package com.clientintake.coreapi.drafting

import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditActor
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.db.jooq.tables.references.DRAFT
import com.clientintake.coreapi.error.ErrorResponse
import com.clientintake.coreapi.guard.GatedEndpoint
import com.clientintake.coreapi.guard.GatedEndpointGuard
import com.clientintake.coreapi.guard.GuardContext
import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpResponse
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.PathVariable
import io.micronaut.json.JsonMapper
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.micronaut.security.annotation.Secured
import io.micronaut.security.rules.SecurityRule
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.headers.Header
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.util.UUID

/** A rendered download: the file and its name. */
private class DocxFile(
    val filename: String,
    val bytes: ByteArray,
)

/**
 * The filename of a draft's DOCX: built from the submission ID (the client's reference) and the version, never from
 * client names (LLD §10).
 */
fun docxFilename(
    submissionId: UUID,
    version: Int,
) = "statement-of-claim-$submissionId-v$version.docx"

/**
 * Certified draft download (F9, LLD §6.3): the Statement of Claim as a Word file, rendered from the draft's stored
 * Form 14A document ([renderForm14ADocx]). Runs through [GatedEndpointGuard]: any firm user, `certified` only, and only
 * the certified version. Every download writes one `draft_downloaded` event, in the guard's transaction.
 *
 * The file is streamed in the response, never stored or linked, so there is no URL to expire.
 */
@Controller
@Tag(name = "drafts")
@Secured(SecurityRule.IS_AUTHENTICATED)
@SecurityRequirement(name = "firebase")
open class DownloadController(
    private val guard: GatedEndpointGuard,
    private val auditLog: AuditLog,
    private val jsonMapper: JsonMapper,
) {
    @Get("/drafts/{id}/download")
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(
        operationId = "downloadDraft",
        summary =
            "Download a certified draft as DOCX. Only the certified version of a `certified` submission. Each download " +
                "is recorded in the audit log.",
    )
    @ApiResponse(
        responseCode = "200",
        description = "The Statement of Claim. The filename holds the submission ID and version, never a name.",
        content = [Content(mediaType = DOCX_CONTENT_TYPE, schema = Schema(type = "string", format = "binary"))],
        headers = [
            Header(
                name = HttpHeaders.CONTENT_DISPOSITION,
                description = "`attachment; filename=\"statement-of-claim-<submissionId>-v<version>.docx\"`",
                schema = Schema(type = "string"),
            ),
        ],
    )
    @ApiResponse(
        responseCode = "401",
        description = "Missing or invalid token",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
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
    @ApiResponse(
        responseCode = "409",
        description =
            "`INVALID_STATE`: the submission isn't `certified`. `MATTER_DECLINED`: a match was resolved as `decline`.",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "422",
        description = "`PRECONDITION_FAILED` on `draft`: this version isn't the certified one",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    open fun download(
        @PathVariable id: UUID,
        user: CurrentUser,
    ): HttpResponse<ByteArray> {
        val file = guard.run(user, GatedEndpoint.DOWNLOAD, id) { ctx -> download(ctx) }
        return HttpResponse
            .ok(file.bytes)
            .contentType(DOCX_CONTENT_TYPE)
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"${file.filename}\"")
            .header(HttpHeaders.CACHE_CONTROL, "no-store")
    }

    private fun download(ctx: GuardContext): DocxFile {
        val submissionId = ctx.submission.id!!
        val draftId = ctx.draftId!!
        val (version, stored) =
            ctx.tx
                .select(DRAFT.VERSION, DRAFT.DOCUMENT)
                .from(DRAFT)
                .where(DRAFT.ID.eq(draftId))
                .fetchSingle()
        // Only drafts completed before the document was stored (development data) lack one.
        val document = jsonMapper.readValue(checkNotNull(stored) { "draft has no document" }.data(), Form14A::class.java)!!
        val bytes = renderForm14ADocx(document)
        auditLog.record(
            ctx.tx,
            AuditActor(ctx.user.firmId, ctx.user.id),
            AuditAction.DRAFT_DOWNLOADED,
            AuditEntity.DRAFT,
            draftId,
            mapOf("submissionId" to submissionId, "draftVersion" to version!!),
        )
        return DocxFile(docxFilename(submissionId, version), bytes)
    }
}
