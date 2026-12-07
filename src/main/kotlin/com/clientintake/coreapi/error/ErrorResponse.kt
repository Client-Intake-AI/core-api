package com.clientintake.coreapi.error

import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.MediaType
import io.micronaut.http.MutableHttpResponse
import io.micronaut.serde.annotation.Serdeable

/** The one error shape every endpoint returns: `{ "error": { "code": "...", "message": "..." } }`. */
@Serdeable
data class ErrorResponse(
    val error: ErrorBody,
)

@Serdeable
data class ErrorBody(
    val code: String,
    val message: String,
    /** Per-field validation errors; omitted when empty. */
    val fields: List<FieldError>? = null,
)

@Serdeable
data class FieldError(
    val field: String,
    val message: String,
)

/**
 * Throw from any handler to return a specific status and machine-readable code,
 * e.g. `ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "...")`.
 * The message and [fields] are returned to the caller, so they must never contain client data.
 */
class ApiException(
    val status: HttpStatus,
    val code: String,
    override val message: String,
    val fields: List<FieldError>? = null,
) : RuntimeException(message)

/** Generic error for a status: code is the status name (e.g. NOT_FOUND), message the reason phrase. */
fun statusError(status: HttpStatus) = ErrorResponse(ErrorBody(status.name, status.reason))

fun errorResponse(
    status: HttpStatus,
    code: String,
    message: String,
    fields: List<FieldError>? = null,
): MutableHttpResponse<ErrorResponse> =
    HttpResponse
        .status<ErrorResponse>(status)
        .contentType(MediaType.APPLICATION_JSON_TYPE)
        .body(ErrorResponse(ErrorBody(code, message, fields)))
