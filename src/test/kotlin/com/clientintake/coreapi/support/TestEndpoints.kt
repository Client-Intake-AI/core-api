package com.clientintake.coreapi.support

import com.clientintake.coreapi.error.ApiException
import io.micronaut.context.annotation.Requires
import io.micronaut.http.HttpStatus
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.Post
import io.micronaut.serde.annotation.Serdeable
import jakarta.validation.Valid
import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank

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

/** Test-only routes for exercising error handling, logging, and serialization. */
@Requires(env = ["test"])
@Controller("/test")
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
