package com.clientintake.coreapi.auth

import com.clientintake.coreapi.db.jooq.tables.references.APP_USER
import com.clientintake.coreapi.db.jooq.tables.references.FIRM
import com.clientintake.coreapi.error.ErrorResponse
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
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

/** Sign-in, token refresh, and sign-out happen in the browser (Firebase JS SDK); there are no login endpoints. */
@Controller("/auth")
@Tag(name = "auth")
@Secured(SecurityRule.IS_AUTHENTICATED)
@SecurityScheme(name = "firebase", type = SecuritySchemeType.HTTP, scheme = "bearer", bearerFormat = "Firebase ID token")
@SecurityRequirement(name = "firebase")
class AuthController(
    private val dsl: DSLContext,
) {
    @Get("/me")
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(summary = "The signed-in user: id, name, email, role, firm, and LSO number.")
    @ApiResponse(responseCode = "200", description = "The signed-in user")
    @ApiResponse(
        responseCode = "401",
        description = "Missing, invalid, expired, or revoked token, or no active user",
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
