package com.clientintake.coreapi.auth

import com.clientintake.coreapi.error.ErrorResponse
import com.clientintake.coreapi.error.errorResponse
import io.micronaut.context.annotation.Replaces
import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.server.exceptions.ExceptionHandler
import io.micronaut.security.authentication.AuthorizationException
import io.micronaut.security.authentication.DefaultAuthorizationExceptionHandler
import jakarta.inject.Singleton

/** Security rejections in the shared error shape: 401 `UNAUTHENTICATED` without a valid token, 403 `FORBIDDEN` otherwise. */
@Singleton
@Replaces(DefaultAuthorizationExceptionHandler::class)
class AuthorizationErrorHandler : ExceptionHandler<AuthorizationException, HttpResponse<ErrorResponse>> {
    override fun handle(
        request: HttpRequest<*>,
        exception: AuthorizationException,
    ): HttpResponse<ErrorResponse> =
        if (exception.isForbidden) {
            errorResponse(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not allowed")
        } else {
            errorResponse(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "A valid sign-in token is required")
                .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
        }
}
