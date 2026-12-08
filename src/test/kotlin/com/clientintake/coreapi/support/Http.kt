package com.clientintake.coreapi.support

import com.clientintake.coreapi.captcha.CAPTCHA_HEADER
import com.clientintake.coreapi.captcha.TEST_CAPTCHA_TOKEN
import io.micronaut.core.type.Argument
import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpRequest
import io.micronaut.http.MutableHttpRequest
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

/** Adds the token the test CAPTCHA provider accepts (public intake and attachment uploads need one). */
fun <T : Any> MutableHttpRequest<T>.withCaptcha(): MutableHttpRequest<T> = header(CAPTCHA_HEADER, TEST_CAPTCHA_TOKEN)
