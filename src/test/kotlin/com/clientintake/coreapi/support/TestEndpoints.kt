package com.clientintake.coreapi.support

import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.auth.fetchFirmOwned
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.error.ApiException
import io.micronaut.context.annotation.Requires
import io.micronaut.http.HttpStatus
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.Post
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.micronaut.security.annotation.Secured
import io.micronaut.security.rules.SecurityRule
import io.micronaut.serde.annotation.Serdeable
import jakarta.validation.Valid
import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank
import org.jooq.DSLContext
import java.util.UUID

@Serdeable
data class SampleRequest(
    @field:NotBlank val clientName: String,
    @field:Email val contactEmail: String,
)

@Serdeable
data class SampleResponse(
    val submissionId: String,
    val receivedFields: Int,
)

/** Test-only routes for exercising error handling, logging, and serialization. Anonymous. */
@Requires(env = ["test"])
@Controller("/test")
@Secured(SecurityRule.IS_ANONYMOUS)
open class TestEndpoints {
    @Post("/echo")
    open fun echo(
        @Valid @Body body: SampleRequest,
    ) = SampleResponse(submissionId = "sub-123", receivedFields = 2)

    @Get("/conflict")
    fun conflict(): String = throw ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "Submission is not in conflict_review")

    @Get("/boom")
    fun boom(): String = throw IllegalStateException("Jane Client's narrative leaked into an exception")
}

/** Test-only secured routes that use the firm-scope and role helpers the way real handlers will. */
@Requires(env = ["test"])
@Controller("/test/secured")
@Secured(SecurityRule.IS_AUTHENTICATED)
class SecuredTestEndpoints(
    private val dsl: DSLContext,
) {
    @Get("/submissions/{id}")
    @ExecuteOn(TaskExecutors.BLOCKING)
    fun submission(
        @PathVariable id: UUID,
        user: CurrentUser,
    ): Map<String, String> = mapOf("id" to dsl.fetchFirmOwned(SUBMISSION, SUBMISSION.ID, SUBMISSION.FIRM_ID, id, user).id.toString())

    @Get("/lawyer-only")
    fun lawyerOnly(user: CurrentUser): Map<String, String> {
        user.requireLawyer()
        return mapOf("ok" to "true")
    }
}
