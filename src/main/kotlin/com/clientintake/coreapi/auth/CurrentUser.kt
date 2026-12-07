package com.clientintake.coreapi.auth

import com.clientintake.coreapi.db.jooq.enums.UserRole
import com.clientintake.coreapi.error.ApiException
import io.micronaut.core.bind.ArgumentBinder.BindingResult
import io.micronaut.core.convert.ArgumentConversionContext
import io.micronaut.core.type.Argument
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpStatus
import io.micronaut.http.bind.binders.TypedRequestArgumentBinder
import io.micronaut.security.authentication.Authentication
import jakarta.inject.Singleton
import java.util.Optional
import java.util.UUID

/**
 * The signed-in firm user, attached to every authenticated request. Firm, role, and LSO number come from
 * `app_user`, never from Firebase claims. Add it as a controller parameter to receive it.
 */
data class CurrentUser(
    val id: UUID,
    val firmId: UUID,
    val role: UserRole,
    val lsoNumber: String?,
) : Authentication {
    /** The local user ID: never the email or name, so it is safe wherever a principal name is logged. */
    override fun getName(): String = id.toString()

    override fun getRoles(): Collection<String> = listOf(role.literal)

    override fun getAttributes(): Map<String, Any> = emptyMap()

    /** For lawyer-only actions (resolve, authorize, certify). Throws 403 for staff. */
    fun requireLawyer() {
        if (role != UserRole.LAWYER) throw ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "This action requires the lawyer role")
    }

    /** For actions limited to some roles (e.g. editing the conflict list). Throws 403 for any other role. */
    fun requireAnyRole(allowed: Set<UserRole>) {
        if (role !in allowed) throw ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Your role can't perform this action")
    }

    /**
     * Firm scoping: throws 404 when the resource doesn't exist ([resourceFirmId] null) and 403 when it belongs to
     * another firm. See [fetchFirmOwned] to load and check a row in one step.
     */
    fun requireSameFirm(resourceFirmId: UUID?) {
        if (resourceFirmId == null) throw ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Not found")
        if (resourceFirmId != firmId) throw ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Belongs to another firm")
    }
}

/** Lets controllers declare a [CurrentUser] parameter. Only bound on secured routes, where it is always present. */
@Singleton
class CurrentUserArgumentBinder : TypedRequestArgumentBinder<CurrentUser> {
    override fun argumentType(): Argument<CurrentUser> = Argument.of(CurrentUser::class.java)

    override fun bind(
        context: ArgumentConversionContext<CurrentUser>,
        source: HttpRequest<*>,
    ): BindingResult<CurrentUser> {
        val user: Optional<CurrentUser> = source.getUserPrincipal(CurrentUser::class.java)
        return BindingResult { user }
    }
}
