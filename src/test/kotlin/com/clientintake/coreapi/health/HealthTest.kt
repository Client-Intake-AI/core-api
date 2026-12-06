package com.clientintake.coreapi.health

import com.clientintake.coreapi.support.send
import io.micronaut.http.HttpRequest
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The test environment points the database at a closed port, so it is unreachable here. */
@MicronautTest
class HealthTest {
    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    @Test
    fun `health returns 200 with the service version`() {
        val response = client.send(HttpRequest.GET<Any>("/health"))

        assertEquals(200, response.status)
        assertEquals("""{"status":"ok","version":"0.1.0"}""", response.body)
    }

    @Test
    fun `ready returns 503 in the error shape when the database is unreachable`() {
        val response = client.send(HttpRequest.GET<Any>("/ready"))

        assertEquals(503, response.status)
        assertEquals("""{"error":{"code":"NOT_READY","message":"Database is not reachable"}}""", response.body)
    }
}
