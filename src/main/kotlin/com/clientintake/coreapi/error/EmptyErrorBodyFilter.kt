package com.clientintake.coreapi.error

import io.micronaut.core.annotation.Order
import io.micronaut.core.order.Ordered
import io.micronaut.http.MediaType
import io.micronaut.http.MutableHttpResponse
import io.micronaut.http.annotation.ResponseFilter
import io.micronaut.http.annotation.ServerFilter

/**
 * Some framework filters reply with a bare status and no body (e.g. CORS rejects a disallowed origin with 403).
 * Give those the shared error shape too. Runs outside the CORS filter so it sees its responses.
 */
@ServerFilter(ServerFilter.MATCH_ALL_PATTERN)
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
class EmptyErrorBodyFilter {
    @ResponseFilter
    fun fillEmptyErrorBody(response: MutableHttpResponse<*>) {
        if (response.code() >= 400 && response.body() == null) {
            response.contentType(MediaType.APPLICATION_JSON_TYPE).body(statusError(response.status()))
        }
    }
}
