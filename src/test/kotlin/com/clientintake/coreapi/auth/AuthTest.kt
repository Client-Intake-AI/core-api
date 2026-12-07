package com.clientintake.coreapi.auth

import com.clientintake.coreapi.db.jooq.enums.UserRole
import com.clientintake.coreapi.error.ApiException
import com.clientintake.coreapi.support.send
import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpStatus
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID

private const val UNAUTHENTICATED = """{"error":{"code":"UNAUTHENTICATED","message":"A valid sign-in token is required"}}"""

/** Auth rules that need no database. Token-to-user checks are in [AuthIntegrationTest]. */
@MicronautTest
class AuthTest {
    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    private val firm = UUID.randomUUID()
    private val lawyer = CurrentUser(UUID.randomUUID(), firm, UserRole.LAWYER, "12345A")
    private val staff = CurrentUser(UUID.randomUUID(), firm, UserRole.STAFF, null)

    @ParameterizedTest
    @ValueSource(strings = ["/auth/me", "/test/secured/lawyer-only"])
    fun `a secured route without a token returns 401 in the error shape`(path: String) {
        val response = client.send(HttpRequest.GET<Any>(path))

        assertEquals(401, response.status)
        assertEquals(UNAUTHENTICATED, response.body)
        assertEquals("Bearer", response.headers[HttpHeaders.WWW_AUTHENTICATE])
    }

    @ParameterizedTest
    @ValueSource(strings = ["Basic dXNlcjpwYXNz", "Bearer", "Bearer ", "valid-uid", "Bearer two tokens"])
    fun `a malformed authorization header returns 401`(header: String) {
        val response = client.send(HttpRequest.GET<Any>("/auth/me").header(HttpHeaders.AUTHORIZATION, header))

        assertEquals(401, response.status)
        assertEquals(UNAUTHENTICATED, response.body)
    }

    @ParameterizedTest
    @ValueSource(strings = ["expired", "revoked", "unverified-email", "garbage"])
    fun `a token the verifier refuses returns 401`(token: String) {
        val response = client.send(HttpRequest.GET<Any>("/auth/me").bearerAuth(token))

        assertEquals(401, response.status)
        assertEquals(UNAUTHENTICATED, response.body)
    }

    @Test
    fun `health and ready stay anonymous`() {
        assertEquals(200, client.send(HttpRequest.GET<Any>("/health")).status)
        // No database in unit tests: 503 (not 401) shows the route was reached without a token.
        assertEquals(503, client.send(HttpRequest.GET<Any>("/ready")).status)
    }

    @Test
    fun `public routes are anonymous`() {
        // No /public route exists yet, so reaching routing at all (404, not 401) shows the path is open.
        assertEquals(404, client.send(HttpRequest.GET<Any>("/public/intake")).status)
    }

    @Test
    fun `bearer token is read case-insensitively and trimmed`() {
        assertEquals("abc.def", bearerToken(HttpRequest.GET<Any>("/").header(HttpHeaders.AUTHORIZATION, "bearer  abc.def ")))
        assertNull(bearerToken(HttpRequest.GET<Any>("/")))
    }

    @Test
    fun `lawyer-only helper refuses staff with 403 and allows lawyers`() {
        val error = assertThrows<ApiException> { staff.requireLawyer() }

        assertEquals(HttpStatus.FORBIDDEN, error.status)
        assertDoesNotThrow { lawyer.requireLawyer() }
    }

    @Test
    fun `firm scope helper returns 403 for another firm and 404 for a missing resource`() {
        assertEquals(HttpStatus.FORBIDDEN, assertThrows<ApiException> { lawyer.requireSameFirm(UUID.randomUUID()) }.status)
        assertEquals(HttpStatus.NOT_FOUND, assertThrows<ApiException> { lawyer.requireSameFirm(null) }.status)
        assertDoesNotThrow { lawyer.requireSameFirm(firm) }
    }
}
