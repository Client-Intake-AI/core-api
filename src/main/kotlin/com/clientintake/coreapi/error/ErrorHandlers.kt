package com.clientintake.coreapi.error

import com.clientintake.coreapi.logging.requestId
import io.micronaut.context.annotation.Replaces
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.MediaType
import io.micronaut.http.MutableHttpResponse
import io.micronaut.http.server.exceptions.ExceptionHandler
import io.micronaut.http.server.exceptions.response.ErrorContext
import io.micronaut.http.server.exceptions.response.ErrorResponseProcessor
import io.micronaut.validation.exceptions.ConstraintExceptionHandler
import jakarta.inject.Singleton
import jakarta.validation.ConstraintViolationException
import org.slf4j.LoggerFactory

/**
 * Framework errors (unknown route, wrong method, unreadable body, ...) use the shared shape.
 * Framework messages are dropped on purpose: they can echo request content (client data).
 */
@Singleton
@Replaces(ErrorResponseProcessor::class)
class JsonErrorResponseProcessor : ErrorResponseProcessor<ErrorResponse> {
    override fun processResponse(
        errorContext: ErrorContext,
        response: MutableHttpResponse<*>,
    ): MutableHttpResponse<ErrorResponse> =
        response
            .contentType(MediaType.APPLICATION_JSON_TYPE)
            .body(statusError(response.status()))
}

@Singleton
class ApiExceptionHandler : ExceptionHandler<ApiException, HttpResponse<ErrorResponse>> {
    override fun handle(
        request: HttpRequest<*>,
        exception: ApiException,
    ): HttpResponse<ErrorResponse> = errorResponse(exception.status, exception.code, exception.message, exception.fields)
}

/** Bean validation failures are 422 with per-field errors (CLAUDE.md API conventions). */
@Singleton
@Replaces(ConstraintExceptionHandler::class)
class ValidationExceptionHandler : ExceptionHandler<ConstraintViolationException, HttpResponse<ErrorResponse>> {
    override fun handle(
        request: HttpRequest<*>,
        exception: ConstraintViolationException,
    ): HttpResponse<ErrorResponse> {
        val fields =
            exception.constraintViolations
                .map { FieldError(it.propertyPath.last().name, it.message) }
                .sortedBy { it.field }
        return errorResponse(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "Request validation failed", fields)
    }
}

/** Anything unhandled is a 500. Only the exception type is logged: its message may contain client data. */
@Singleton
class UnhandledExceptionHandler : ExceptionHandler<Exception, HttpResponse<ErrorResponse>> {
    private val log = LoggerFactory.getLogger(UnhandledExceptionHandler::class.java)

    override fun handle(
        request: HttpRequest<*>,
        exception: Exception,
    ): HttpResponse<ErrorResponse> {
        log
            .atError()
            .addKeyValue("requestId", request.requestId())
            .addKeyValue("exceptionType", exception.javaClass.name)
            .log("Unhandled exception")
        return errorResponse(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_SERVER_ERROR", "Internal server error")
    }
}
