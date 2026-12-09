package com.clientintake.coreapi.attachments

import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.captcha.CAPTCHA_HEADER
import com.clientintake.coreapi.captcha.CaptchaCheck
import com.clientintake.coreapi.error.ErrorResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.Header
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.Post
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
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Positive
import jakarta.validation.constraints.Size
import java.time.Instant
import java.util.UUID

/** The file the client is about to upload. Validated by [Attachments.createUpload], so every error comes at once. */
@Serdeable
data class AttachmentUploadRequest(
    @field:NotBlank @field:Size(max = 255)
    val filename: String?,
    @field:Schema(type = "string", allowableValues = ["application/pdf", "image/jpeg", "image/png"])
    @field:NotBlank
    val mimeType: String?,
    /** In bytes. The upload must be exactly this size. */
    @field:NotNull @field:Positive
    val size: Long?,
    /** The form's attachment area the file is uploaded in. */
    @field:Schema(type = "string", allowableValues = ["police_report", "medical", "income", "photos"])
    @field:NotBlank
    val category: String?,
) {
    // The filename can name the client: keep it out of logs.
    override fun toString() = "AttachmentUploadRequest(mimeType=$mimeType, size=$size, category=$category)"
}

@Serdeable
data class AttachmentUploadResponse(
    /** Send it in `attachmentIds` with `POST /public/intake`. */
    val attachmentId: UUID,
    /** Signed URL to upload the file to, directly. */
    val uploadUrl: String,
    @field:Schema(allowableValues = ["PUT"])
    val uploadMethod: String,
    /** Headers the upload must send, exactly. The body must be the file, exactly `size` bytes. */
    val uploadHeaders: Map<String, String>,
    /** When [uploadUrl] stops working. */
    val expiresAt: Instant,
) {
    override fun toString() = "AttachmentUploadResponse(attachmentId=$attachmentId, expiresAt=$expiresAt)"
}

@Serdeable
data class AttachmentUrlResponse(
    /** Signed URL that downloads the file. */
    val url: String,
    val expiresAt: Instant,
) {
    override fun toString() = "AttachmentUrlResponse(expiresAt=$expiresAt)"
}

/** Step 1 of an intake upload (anonymous): get a signed URL, upload the file there, then send its ID with the intake. */
@Controller("/public/attachments")
@Tag(name = "public")
@Secured(SecurityRule.IS_ANONYMOUS)
open class PublicAttachmentController(
    private val attachments: Attachments,
    private val captcha: CaptchaCheck,
) {
    @Post
    @Status(HttpStatus.CREATED)
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(
        operationId = "createAttachmentUpload",
        summary = "Get a signed upload URL for an intake attachment",
        description =
            "Checks the declared type and size, then returns a short-lived URL to `PUT` the file to. Link the " +
                "attachment by sending its ID in `attachmentIds` with `POST /public/intake` before the link window " +
                "(`ATTACHMENTS_LINK_WINDOW`, default 24 hours) ends; unlinked uploads are then deleted.",
    )
    @ApiResponse(responseCode = "201", description = "Upload URL issued")
    @ApiResponse(
        responseCode = "422",
        description =
            "`CAPTCHA_REQUIRED` or `CAPTCHA_INVALID` (checked first; nothing stored), or `VALIDATION_FAILED`: " +
                "missing filename, unsupported type, or a size of 0 or over the limit",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "429",
        description = "`RATE_LIMITED`: too many requests from this IP address. `Retry-After` gives the seconds to wait",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "503",
        description = "`CAPTCHA_UNAVAILABLE`: the CAPTCHA provider couldn't be reached. Nothing was stored; try again",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    open fun create(
        @Parameter(description = "Token from the CAPTCHA widget. Single use: get a new one for each request.")
        @Header(CAPTCHA_HEADER) captchaToken: String?,
        @Body body: AttachmentUploadRequest,
    ): AttachmentUploadResponse {
        captcha.require(captchaToken)
        val ticket = attachments.createUpload(body)
        return AttachmentUploadResponse(
            attachmentId = ticket.attachmentId,
            uploadUrl = ticket.upload.url,
            uploadMethod = "PUT",
            uploadHeaders = mapOf("Content-Type" to ticket.mime),
            expiresAt = ticket.upload.expiresAt,
        )
    }
}

/** Firm users download a submission's attachments through short-lived signed URLs. Any signed-in firm user. */
@Controller
@Tag(name = "submissions")
@Secured(SecurityRule.IS_AUTHENTICATED)
@SecurityRequirement(name = "firebase")
open class AttachmentUrlController(
    private val attachments: Attachments,
) {
    @Get("/submissions/{id}/attachments/{attachmentId}/url")
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(
        operationId = "getAttachmentUrl",
        summary = "Get a signed download URL for a submission's attachment, once its malware scan is clean",
    )
    @ApiResponse(responseCode = "200", description = "Download URL issued")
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
        description = "No such submission, or no such attachment on it",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "409",
        description = "`INVALID_STATE`: the scan status isn't `clean` (still `pending`, `infected`, or `failed`)",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    open fun url(
        @PathVariable id: UUID,
        @PathVariable attachmentId: UUID,
        user: CurrentUser,
    ): AttachmentUrlResponse {
        val signed = attachments.downloadUrl(user, id, attachmentId)
        return AttachmentUrlResponse(signed.url, signed.expiresAt)
    }
}
