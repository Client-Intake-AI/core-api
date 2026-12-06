package com.clientintake.coreapi.health

import com.clientintake.coreapi.support.send
import io.micronaut.http.HttpRequest
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.postgresql.PostgreSQLContainer

@Tag("integration")
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReadinessIntegrationTest : TestPropertyProvider {
    private val postgres = PostgreSQLContainer("postgres:17-alpine")

    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    override fun getProperties(): Map<String, String> {
        postgres.start()
        return mapOf(
            "datasources.default.url" to postgres.jdbcUrl,
            "datasources.default.username" to postgres.username,
            "datasources.default.password" to postgres.password,
        )
    }

    @Test
    fun `ready returns 200 when the database is reachable`() {
        val response = client.send(HttpRequest.GET<Any>("/ready"))

        assertEquals(200, response.status)
        assertEquals("""{"status":"ready"}""", response.body)
    }
}
