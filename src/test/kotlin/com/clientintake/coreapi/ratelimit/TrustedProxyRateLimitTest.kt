package com.clientintake.coreapi.ratelimit

import com.clientintake.coreapi.support.send
import io.micronaut.context.annotation.Property
import io.micronaut.http.HttpRequest
import io.micronaut.http.MediaType
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Behind a trusted load balancer (here 127.0.0.1, the test client), each forwarded client IP has its own limit. */
@MicronautTest
@Property(name = "client-ip.trusted-proxies", value = "127.0.0.1/32")
@Property(name = "rate-limit.routes.intake.limit", value = "1")
class TrustedProxyRateLimitTest {
    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    private fun intakeFrom(forwardedFor: String) =
        client
            .send(
                HttpRequest
                    .POST("/public/intake", "{}")
                    .contentType(MediaType.APPLICATION_JSON_TYPE)
                    .header("X-Forwarded-For", forwardedFor),
            ).status

    @Test
    fun `clients behind a trusted proxy are limited by their forwarded address`() {
        assertEquals(422, intakeFrom("203.0.113.1"))
        assertEquals(429, intakeFrom("203.0.113.1"))
        // A spoofed entry left of the one the proxy wrote changes nothing.
        assertEquals(429, intakeFrom("198.51.100.9, 203.0.113.1"))

        assertEquals(422, intakeFrom("203.0.113.2"))
    }
}
