package com.clientintake.coreapi.logging

import io.micronaut.core.annotation.Order
import io.micronaut.core.order.Ordered
import io.micronaut.http.HttpRequest
import io.micronaut.http.MutableHttpResponse
import io.micronaut.http.annotation.RequestFilter
import io.micronaut.http.annotation.ResponseFilter
import io.micronaut.http.annotation.ServerFilter
import org.slf4j.LoggerFactory
import java.util.UUID

const val REQUEST_ID_HEADER = "X-Request-Id"
private const val REQUEST_ID_ATTR = "coreapi.requestId"
private const val START_NANOS_ATTR = "coreapi.startNanos"

// Accept a caller's ID only if it can't smuggle anything into the logs.
private val SAFE_REQUEST_ID = Regex("^[A-Za-z0-9-]{1,64}$")

fun HttpRequest<*>.requestId(): String? = getAttribute(REQUEST_ID_ATTR, String::class.java).orElse(null)

/**
 * One structured log line per request: method, path (no query string), status, latency, request ID.
 * Never logs request or response bodies, headers, or query parameters (they can hold client data).
 * Runs first so it also sees responses produced by other filters (e.g. CORS rejections).
 */
@ServerFilter(ServerFilter.MATCH_ALL_PATTERN)
@Order(Ordered.HIGHEST_PRECEDENCE)
class RequestLogFilter {
    private val log = LoggerFactory.getLogger("http.request")

    @RequestFilter
    fun start(request: HttpRequest<*>) {
        val incoming = request.headers[REQUEST_ID_HEADER]
        val id = if (incoming != null && SAFE_REQUEST_ID.matches(incoming)) incoming else UUID.randomUUID().toString()
        request.setAttribute(REQUEST_ID_ATTR, id)
        request.setAttribute(START_NANOS_ATTR, System.nanoTime())
    }

    @ResponseFilter
    fun finish(
        request: HttpRequest<*>,
        response: MutableHttpResponse<*>,
    ) {
        val id = request.requestId()
        val start = request.getAttribute(START_NANOS_ATTR, Long::class.javaObjectType).orElse(null)
        if (id != null) response.header(REQUEST_ID_HEADER, id)
        log
            .atInfo()
            .addKeyValue("method", request.methodName)
            .addKeyValue("path", request.path)
            .addKeyValue("status", response.code())
            .addKeyValue("latencyMs", start?.let { (System.nanoTime() - it) / 1_000_000 })
            .addKeyValue("requestId", id)
            .log("request")
    }
}
