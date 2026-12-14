package com.clientintake.coreapi.ratelimit

import com.clientintake.coreapi.support.TestResponse
import com.clientintake.coreapi.support.send
import io.micronaut.context.annotation.Property
import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpRequest
import io.micronaut.http.MediaType
import io.micronaut.http.MutableHttpRequest
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Per-IP limits on `/public/` routes and `/auth/register` over HTTP. No database: requests under the limit stop at the CAPTCHA check (422),
 * which still counts. A fresh context per test, so each starts with full buckets. The test client connects from
 * 127.0.0.1, which isn't a trusted proxy here.
 */
@MicronautTest(rebuildContext = true)
@Property(name = "rate-limit.routes.intake.limit", value = "2")
@Property(name = "rate-limit.routes.attachments.limit", value = "2")
@Property(name = "rate-limit.routes.register.limit", value = "2")
@Property(name = "rate-limit.default.limit", value = "3")
@Property(name = "rate-limit.default.period", value = "1h")
class RateLimitTest {
    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    private fun intake(): MutableHttpRequest<String> = HttpRequest.POST("/public/intake", "{}").contentType(MediaType.APPLICATION_JSON_TYPE)

    private fun upload(): MutableHttpRequest<String> =
        HttpRequest.POST("/public/attachments", "{}").contentType(MediaType.APPLICATION_JSON_TYPE)

    private fun assertRateLimited(response: TestResponse) {
        assertEquals(429, response.status, response.body)
        assertEquals("""{"error":{"code":"RATE_LIMITED","message":"Too many requests. Please try again later"}}""", response.body)
    }

    @Test
    fun `going over a route's limit returns 429 with Retry-After`() {
        repeat(2) { assertEquals(422, client.send(intake()).status) }

        val response = client.send(intake())

        assertRateLimited(response)
        val retryAfter = response.headers[HttpHeaders.RETRY_AFTER]!!.toLong()
        // 2 requests per hour refill one every 30 minutes.
        assertTrue(retryAfter in 1..1800, "Retry-After: $retryAfter")
    }

    @Test
    fun `a 429 carries CORS headers so the browser can read Retry-After`() {
        repeat(2) { client.send(intake()) }

        val response = client.send(intake().header(HttpHeaders.ORIGIN, "https://allowed.example"))

        assertRateLimited(response)
        assertEquals("https://allowed.example", response.headers[HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN])
        assertTrue(response.headers.getAll(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS).contains("Retry-After"))
    }

    @Test
    fun `each configured route has its own limit`() {
        repeat(2) { client.send(intake()) }
        assertRateLimited(client.send(intake()))

        repeat(2) { assertEquals(422, client.send(upload()).status) }
        assertRateLimited(client.send(upload()))
    }

    @Test
    fun `registration is limited per IP although it isn't under public`() {
        // No token: the handler answers 401, which still counts.
        fun register() = client.send(HttpRequest.POST("/auth/register", """{"name":"x"}""").contentType(MediaType.APPLICATION_JSON_TYPE))
        repeat(2) { assertEquals(401, register().status) }

        val response = register()

        assertRateLimited(response)
        assertTrue(response.headers[HttpHeaders.RETRY_AFTER]!!.toLong() in 1..1800)
        // Other firm routes stay unlimited.
        assertEquals(401, client.send(HttpRequest.GET<Any>("/auth/me")).status)
    }

    @Test
    fun `other spellings of a route share its limit`() {
        // All three reach the intake handler; the limit follows the route, not the raw path.
        for (path in listOf("/public/intake/", "//public/intake")) {
            assertEquals(422, client.send(HttpRequest.POST(path, "{}").contentType(MediaType.APPLICATION_JSON_TYPE)).status)
        }

        assertRateLimited(client.send(HttpRequest.POST("/public//intake", "{}").contentType(MediaType.APPLICATION_JSON_TYPE)))
    }

    @Test
    fun `other public paths, known or not, share the default limit`() {
        assertEquals(404, client.send(HttpRequest.GET<Any>("/public/a")).status)
        assertEquals(404, client.send(HttpRequest.GET<Any>("/public/b")).status)
        assertEquals(404, client.send(HttpRequest.GET<Any>("/public/c")).status)

        assertRateLimited(client.send(HttpRequest.GET<Any>("/public/d")))
    }

    @Test
    fun `firm routes and health checks are not affected by the public limit`() {
        repeat(10) {
            assertEquals(401, client.send(HttpRequest.GET<Any>("/submissions")).status)
            assertEquals(401, client.send(HttpRequest.GET<Any>("/auth/me")).status)
            assertEquals(200, client.send(HttpRequest.GET<Any>("/health")).status)
        }
    }

    @Test
    fun `a spoofed forwarded header from an untrusted source can't bypass the limit`() {
        repeat(2) { i -> assertEquals(422, client.send(intake().header("X-Forwarded-For", "203.0.113.$i")).status) }

        assertRateLimited(client.send(intake().header("X-Forwarded-For", "203.0.113.99")))
        assertRateLimited(client.send(intake().header("X-Forwarded-For", "198.51.100.7, 203.0.113.100")))
    }
}
