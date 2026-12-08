package com.clientintake.coreapi

import com.clientintake.coreapi.support.send
import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpMethod
import io.micronaut.http.HttpRequest
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

private const val FORBIDDEN_BODY = """{"error":{"code":"FORBIDDEN","message":"Forbidden"}}"""

/** application-test.properties allows only https://allowed.example. */
@MicronautTest
class CorsTest {
    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    private fun preflight(origin: String) =
        HttpRequest
            .OPTIONS<Any>("/health")
            .header(HttpHeaders.ORIGIN, origin)
            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, HttpMethod.GET.name)

    @Test
    fun `preflight from the configured origin is allowed`() {
        val response = client.send(preflight("https://allowed.example"))

        assertEquals(200, response.status)
        assertEquals("https://allowed.example", response.headers[HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN])
    }

    @Test
    fun `preflight from any other origin is rejected`() {
        val response = client.send(preflight("https://evil.example"))

        assertEquals(403, response.status)
        assertEquals(FORBIDDEN_BODY, response.body)
        assertNull(response.headers[HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN])
    }

    @Test
    fun `simple request from the configured origin gets CORS headers`() {
        val response = client.send(HttpRequest.GET<Any>("/health").header(HttpHeaders.ORIGIN, "https://allowed.example"))

        assertEquals("https://allowed.example", response.headers[HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN])
        assertEquals(listOf("X-Request-Id", "Retry-After"), response.headers.getAll(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS))
    }

    @Test
    fun `simple request from any other origin is rejected`() {
        val response = client.send(HttpRequest.GET<Any>("/health").header(HttpHeaders.ORIGIN, "https://evil.example"))

        assertEquals(403, response.status)
        assertEquals(FORBIDDEN_BODY, response.body)
        assertNull(response.headers[HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN])
    }

    @Test
    fun `preflight allows the Authorization header from the configured origin`() {
        val response =
            client.send(
                preflight("https://allowed.example").header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "Authorization"),
            )

        assertEquals(200, response.status)
        assertEquals("Authorization", response.headers[HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS])
    }
}
