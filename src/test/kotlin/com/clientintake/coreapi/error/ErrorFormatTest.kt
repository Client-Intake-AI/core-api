package com.clientintake.coreapi.error

import com.clientintake.coreapi.support.send
import io.micronaut.http.HttpRequest
import io.micronaut.http.MediaType
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

@MicronautTest
class ErrorFormatTest {
    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    private fun jsonPost(
        path: String,
        body: String,
    ) = HttpRequest.POST(path, body).contentType(MediaType.APPLICATION_JSON_TYPE)

    @Test
    fun `api exception returns its status and code`() {
        val response = client.send(HttpRequest.GET<Any>("/test/conflict"))

        assertEquals(409, response.status)
        assertEquals(
            """{"error":{"code":"INVALID_STATE","message":"Submission is not in conflict_review"}}""",
            response.body,
        )
    }

    @Test
    fun `unknown route returns 404 in the error shape`() {
        val response = client.send(HttpRequest.GET<Any>("/no-such-route"))

        assertEquals(404, response.status)
        assertEquals("""{"error":{"code":"NOT_FOUND","message":"Not Found"}}""", response.body)
    }

    @Test
    fun `wrong method returns 405 in the error shape`() {
        val response = client.send(HttpRequest.DELETE<Any>("/health"))

        assertEquals(405, response.status)
        assertEquals("""{"error":{"code":"METHOD_NOT_ALLOWED","message":"Method Not Allowed"}}""", response.body)
    }

    @Test
    fun `malformed json returns 400 without echoing the body`() {
        val response = client.send(jsonPost("/test/echo", """{"clientName": "Jane Client", """))

        assertEquals(400, response.status)
        assertEquals("""{"error":{"code":"BAD_REQUEST","message":"Bad Request"}}""", response.body)
    }

    @Test
    fun `validation failure returns 422 with per-field errors`() {
        val response = client.send(jsonPost("/test/echo", """{"clientName": "", "contactEmail": "not-an-email"}"""))

        assertEquals(422, response.status)
        assertEquals(
            """{"error":{"code":"VALIDATION_FAILED","message":"Request validation failed","fields":[""" +
                """{"field":"clientName","message":"must not be blank"},""" +
                """{"field":"contactEmail","message":"must be a well-formed email address"}]}}""",
            response.body,
        )
    }

    @Test
    fun `unhandled exception returns 500 without leaking its message`() {
        val response = client.send(HttpRequest.GET<Any>("/test/boom"))

        assertEquals(500, response.status)
        assertEquals("""{"error":{"code":"INTERNAL_SERVER_ERROR","message":"Internal server error"}}""", response.body)
        assertFalse(response.body.contains("Jane"))
    }

    @Test
    fun `json fields are camelCase`() {
        val response = client.send(jsonPost("/test/echo", """{"clientName": "A", "contactEmail": "a@example.com"}"""))

        assertEquals(200, response.status)
        assertEquals("""{"submissionId":"sub-123","receivedFields":2}""", response.body)
    }
}
