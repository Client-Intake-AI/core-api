package com.clientintake.coreapi.auth

import com.clientintake.coreapi.db.jooq.enums.UserStatus
import com.clientintake.coreapi.db.jooq.tables.references.APP_USER
import com.clientintake.coreapi.db.jooq.tables.references.FIRM
import com.clientintake.coreapi.error.ErrorResponse
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.Post
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.micronaut.security.annotation.Secured
import io.micronaut.security.rules.SecurityRule
import io.micronaut.serde.annotation.Serdeable
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.security.SecurityScheme
import io.swagger.v3.oas.annotations.tags.Tag
import org.jooq.DSLContext
import java.util.UUID

@Serdeable
data class FirmSummary(
    val id: UUID,
    val name: String,
)

@Serdeable
data class MeResponse(
    val id: UUID,
    val name: String,
    val email: String,
    /** `lawyer` or `staff`. */
    @field:Schema(type = "string", allowableValues = ["lawyer", "staff"])
    val role: String,
    val firm: FirmSummary,
    /** Required for lawyers; null for staff. */
    val lsoNumber: String?,
)

@Serdeable
data class RegisterRequest(
    /** The user's display name, 1 to 200 characters after trimming. */
    @field:Schema(minLength = 1, maxLength = REGISTER_NAME_MAX_LENGTH)
    val name: String?,
)

@Serdeable
data class RegisterResponse(
    /** Always `pending`: the account has no access until a lawyer approves it. */
    @field:Schema(type = "string", allowableValues = ["pending"])
    val status: String,
)

/**
 * Sign-in, token refresh, and sign-out happen in the browser (Firebase JS SDK); there are no login endpoints. Self
 * sign-up creates the Firebase account in the browser, then calls `POST /auth/register` (PRI-62).
 */
@Controller("/auth")
@Tag(name = "auth")
@Secured(SecurityRule.IS_AUTHENTICATED)
@SecurityScheme(name = "firebase", type = SecuritySchemeType.HTTP, scheme = "bearer", bearerFormat = "Firebase ID token")
@SecurityRequirement(name = "firebase")
class AuthController(
    private val dsl: DSLContext,
    private val verifier: TokenVerifier,
    private val registration: UserRegistration,
) {
    // Anonymous at the security layer because the caller has no active app_user yet, so the authentication fetcher
    // can't authenticate them. The handler checks the bearer token itself, and is the only place an unverified email
    // is accepted: P0 sends no email (rule 10), so a lawyer's approval stands in for verification.
    @Post("/register")
    @Secured(SecurityRule.IS_ANONYMOUS)
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(
        operationId = "register",
        summary =
            "Register the signed-in Firebase account as a pending firm user. The email comes from the token. " +
                "The account has no access until a lawyer approves it; until then GET /auth/me answers 403 ACCOUNT_PENDING.",
    )
    @ApiResponse(
        responseCode = "201",
        description = "Registered as pending",
        content = [Content(schema = Schema(implementation = RegisterResponse::class))],
    )
    @ApiResponse(
        responseCode = "200",
        description = "Already registered and still pending: nothing changed",
        content = [Content(schema = Schema(implementation = RegisterResponse::class))],
    )
    @ApiResponse(
        responseCode = "401",
        description = "Missing, invalid, expired, or revoked token, or a token with no email",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "403",
        description = "`FORBIDDEN`: the account was rejected or disabled",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "409",
        description = "`ALREADY_REGISTERED`: the account is already active, or its email belongs to another account",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "422",
        description = "`VALIDATION_FAILED`: `name` is missing, blank, or over 200 characters",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "429",
        description = "`RATE_LIMITED`: too many requests from this address; see `Retry-After`",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    fun register(
        request: HttpRequest<*>,
        @Body body: RegisterRequest,
    ): HttpResponse<RegisterResponse> {
        val token = bearerToken(request) ?: throw unauthenticated()
        val identity = verifier.verify(token) as? TokenCheck.Valid ?: throw unauthenticated()
        val result = registration.register(identity, body.name)
        val response = RegisterResponse(UserStatus.PENDING.literal)
        return if (result.created) HttpResponse.created(response) else HttpResponse.ok(response)
    }

    @Get("/me")
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(summary = "The signed-in user: id, name, email, role, firm, and LSO number.")
    @ApiResponse(responseCode = "200", description = "The signed-in user")
    @ApiResponse(
        responseCode = "401",
        description = "Missing, invalid, expired, or revoked token, or no active user (unknown, rejected, or disabled)",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "403",
        description =
            "`ACCOUNT_PENDING`: registered but not yet approved by a lawyer. Every other firm endpoint answers the same " +
                "for this account.",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    fun me(user: CurrentUser): MeResponse =
        dsl
            .select(APP_USER.NAME, APP_USER.EMAIL, FIRM.ID, FIRM.NAME)
            .from(APP_USER)
            .join(FIRM)
            .on(FIRM.ID.eq(APP_USER.FIRM_ID))
            .where(APP_USER.ID.eq(user.id))
            .and(APP_USER.FIRM_ID.eq(user.firmId))
            .fetchSingle { (name, email, firmId, firmName) ->
                MeResponse(user.id, name!!, email!!, user.role.literal, FirmSummary(firmId!!, firmName!!), user.lsoNumber)
            }
}
