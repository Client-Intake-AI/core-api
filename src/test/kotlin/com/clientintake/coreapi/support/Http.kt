package com.clientintake.coreapi.support

import io.micronaut.core.type.Argument
import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpRequest
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.exceptions.HttpClientResponseException

data class TestResponse(
    val status: Int,
    val body: String,
    val headers: HttpHeaders,
)

/** Sends a request and returns status, raw body, and headers, whatever the status. */
fun HttpClient.send(request: HttpRequest<*>): TestResponse {
    val text = Argument.of(String::class.java)
    return try {
        val response = toBlocking().exchange(request, text, text)
        TestResponse(response.code(), response.body() ?: "", response.headers)
    } catch (e: HttpClientResponseException) {
        TestResponse(e.code(), e.response.getBody(String::class.java).orElse(""), e.response.headers)
    }
}
