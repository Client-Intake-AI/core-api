package com.clientintake.coreapi.intake

import com.clientintake.coreapi.captcha.CAPTCHA_HEADER
import com.clientintake.coreapi.captcha.CaptchaCheck
import com.clientintake.coreapi.error.ErrorResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Header
import io.micronaut.http.annotation.Post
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
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.constraints.AssertTrue
import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.util.UUID

/** The public "Get a Case Review" form. Validated by [IntakeService], so every error is reported at once. */
@Serdeable
data class IntakeRequest(
    @field:NotBlank @field:Size(max = 200)
    val fullName: String?,
    @field:NotBlank @field:Email @field:Size(max = 254)
    val email: String?,
    @field:Pattern(regexp = "^[0-9+() .-]{7,30}$", message = "must be a phone number")
    val phone: String? = null,
    @field:Schema(type = "string", allowableValues = ["pi_motor_vehicle", "pi_slip_and_fall"])
    @field:NotBlank
    val matterType: String?,
    @field:Schema(
        type = "object",
        requiredMode = Schema.RequiredMode.REQUIRED,
        description =
            "The answers, by question key. None is required. The core fields (`opposingParties`, `othersInvolved`, " +
                "`otherDriverInsurer`, `occurredOn`, `narrative`, `outcomeSought`; intake/CoreFields.kt) are optional " +
                "but, when answered, have fixed types and limits. Any other key (`^[a-zA-Z][a-zA-Z0-9]{0,63}$`) is " +
                "accepted when its value is text (at most 10,000 characters), a list of at most 20 texts, or a list " +
                "of at most 10 groups (objects of at most 30 text fields); at most 100 answers and 200 KB. Field " +
                "errors use paths such as `answers.vehicles[0].driver`.",
    )
    val answers: JsonNode?,
    // A list of JSON entries, so a wrong entry is a 422 on that entry rather than a 400 for the body.
    @field:ArraySchema(
        schema = Schema(implementation = IntakeQuestion::class),
        arraySchema =
            Schema(
                requiredMode = Schema.RequiredMode.REQUIRED,
                description =
                    "The questions the client was shown, in order (at most 150, 200 KB). Every answered key must " +
                        "be listed, and a listed core field must have its kind (`textList` for `opposingParties` " +
                        "and `othersInvolved`, else `text`). Labels, section names, and choice values are " +
                        "non-blank, at most 500 characters; `choices` only for `choice` and `choiceSet`, `fields` " +
                        "(at most 30) only for `group`. Other properties are ignored. Stored with the submission.",
            ),
    )
    val questions: List<JsonNode>?,
    /** The "no lawyer-client relationship, no legal advice" disclaimer. Must be `true`; stored with a timestamp. */
    @field:NotNull @field:AssertTrue(message = "must be true")
    val disclaimerAcknowledged: Boolean?,
    /**
     * Attachments from `POST /public/attachments` (PRI-23), linked to the new submission. Each must be unlinked and
     * within its link window; otherwise 422 on `attachmentIds[i]`.
     */
    @field:Size(max = 10)
    val attachmentIds: List<UUID>? = null,
) {
    // Never print client data, even by accident (CLAUDE.md rule 1).
    override fun toString() = "IntakeRequest(matterType=$matterType)"
}

/** Only a reference: no firm data, conflict information, or AI output reaches the client (LLD §4). */
@Serdeable
data class IntakeResponse(
    /** The submission's ID, for the client to quote. */
    val reference: UUID,
)

@Controller("/public/intake")
@Tag(name = "public")
@Secured(SecurityRule.IS_ANONYMOUS)
open class IntakeController(
    private val intake: IntakeService,
    private val captcha: CaptchaCheck,
) {
    @Post
    @Status(HttpStatus.CREATED)
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(
        summary = "Submit the public intake form",
        description = "Creates a submission (status `new`, conflict status `pending`) and queues its conflict check.",
    )
    @ApiResponse(responseCode = "201", description = "Submitted")
    @ApiResponse(
        responseCode = "400",
        description = "The body is not valid JSON or a field has the wrong type",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "422",
        description =
            "`CAPTCHA_REQUIRED` or `CAPTCHA_INVALID` (checked first; nothing stored), or `VALIDATION_FAILED`, with " +
                "an error per field (unsupported matter type, missing disclaimer, an answer over a limit or missing " +
                "from `questions`, an unknown, already linked, or expired attachment, ...)",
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
    open fun submit(
        @Parameter(description = "Token from the CAPTCHA widget. Single use: get a new one for each request.")
        @Header(CAPTCHA_HEADER) captchaToken: String?,
        @Body body: IntakeRequest,
    ): IntakeResponse {
        captcha.require(captchaToken)
        return IntakeResponse(intake.submit(body))
    }
}
