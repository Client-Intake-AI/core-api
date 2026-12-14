package com.clientintake.coreapi.auth

import com.clientintake.coreapi.db.jooq.enums.UserStatus
import com.clientintake.coreapi.db.jooq.tables.references.APP_USER
import com.clientintake.coreapi.support.Fixtures
import com.clientintake.coreapi.support.TestPostgres
import com.clientintake.coreapi.support.TestResponse
import com.clientintake.coreapi.support.send
import io.micronaut.http.HttpMethod
import io.micronaut.http.HttpRequest
import io.micronaut.http.MediaType
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.http.client.multipart.MultipartBody
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import io.micronaut.web.router.Router
import jakarta.inject.Inject
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID
import kotlin.streams.asSequence

private const val ACCOUNT_PENDING =
    """{"error":{"code":"ACCOUNT_PENDING","message":"This account is waiting for a lawyer's approval"}}"""

/** Routes anyone may call: the pending account's answer there isn't about access. */
private val ANONYMOUS_ROUTES = listOf("/health", "/ready", "/public/", "/auth/register")

/**
 * A self-registered account (PRI-62) reaches no firm endpoint until approved. Pending accounts get 403
 * `ACCOUNT_PENDING` everywhere; rejected and disabled ones are unknown (401).
 */
@Tag("integration")
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PendingAccountIntegrationTest : TestPropertyProvider {
    private val database = TestPostgres.migratedDatabase()

    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    @Inject
    lateinit var dsl: DSLContext

    @Inject
    lateinit var router: Router

    private val fixtures by lazy { Fixtures(dsl) }

    override fun getProperties(): Map<String, String> = database.properties()

    private fun me(token: String) = client.send(HttpRequest.GET<Any>("/auth/me").bearerAuth(token))

    private fun pending(): String = UUID.randomUUID().toString().also { fixtures.registeredUser(fixtures.firm(), UserStatus.PENDING, it) }

    /**
     * Every route the API serves except the anonymous ones and test-only `/test/` controllers, with each path variable
     * filled with a random ID and the content type it consumes. HEAD mirrors GET, so it is left out.
     */
    private fun securedRoutes(): List<Triple<HttpMethod, String, MediaType>> =
        router
            .uriRoutes()
            .asSequence()
            .map { route ->
                Triple(
                    route.httpMethod,
                    route.uriMatchTemplate.toPathString().replace(Regex("\\{[^}]+}"), UUID.randomUUID().toString()),
                    route.consumes.firstOrNull { it != MediaType.ALL_TYPE } ?: MediaType.APPLICATION_JSON_TYPE,
                )
            }.filter { (method, path) ->
                method !in setOf(HttpMethod.OPTIONS, HttpMethod.HEAD) &&
                    !path.startsWith("/test/") &&
                    ANONYMOUS_ROUTES.none { path.startsWith(it) }
            }.distinctBy { it.first to it.second }
            .toList()

    @Test
    fun `a pending user gets 403 ACCOUNT_PENDING from auth me`() {
        val response = me("valid-${pending()}")

        assertEquals(403, response.status, response.body)
        assertEquals(ACCOUNT_PENDING, response.body)
    }

    @Test
    fun `a pending user with an unverified email also gets ACCOUNT_PENDING, and nothing more`() {
        val uid = pending()

        assertEquals(ACCOUNT_PENDING, me("unverified-$uid").body)
        assertEquals(ACCOUNT_PENDING, client.send(HttpRequest.GET<Any>("/users").bearerAuth("unverified-$uid")).body)
    }

    @Test
    fun `a pending user is refused by every firm endpoint`() {
        val token = "valid-${pending()}"
        val routes = securedRoutes()
        // The table comes from the router, so a new endpoint is covered without editing this test.
        assertTrue(routes.any { it.second == "/auth/me" } && routes.any { it.second == "/users" }, "routes: $routes")
        assertTrue(routes.size > 20, "routes found: ${routes.size}")

        val refused =
            routes.map { (method, path, contentType) ->
                val request =
                    HttpRequest
                        .create<Any>(method, path)
                        .bearerAuth(token)
                        .apply {
                            if (contentType == MediaType.MULTIPART_FORM_DATA_TYPE) {
                                body(MultipartBody.builder().addPart("file", "x").build()).contentType(contentType)
                            } else if (method.permitsRequestBody()) {
                                body("{}").contentType(contentType)
                            }
                        }
                "$method $path" to client.send(request)
            }

        val wrong = refused.filter { (_, r: TestResponse) -> r.status != 403 || r.body != ACCOUNT_PENDING }
        assertEquals(emptyList<String>(), wrong.map { (call, r) -> "$call -> ${r.status} ${r.body}" })
    }

    @Test
    fun `a rejected user gets 401 from auth me`() {
        val uid = UUID.randomUUID().toString()
        fixtures.registeredUser(fixtures.firm(), UserStatus.REJECTED, uid)

        assertEquals(401, me("valid-$uid").status)
    }

    @Test
    fun `a disabled pending user gets 401 from auth me`() {
        val uid = pending()
        dsl
            .update(APP_USER)
            .set(APP_USER.DISABLED_AT, DSL.currentOffsetDateTime())
            .where(APP_USER.FIREBASE_UID.eq(uid))
            .execute()

        assertEquals(401, me("valid-$uid").status)
    }

    @Test
    fun `an active user with an unverified email is refused with 401`() {
        val uid = UUID.randomUUID().toString()
        fixtures.staff(fixtures.firm(), uid)
        assertEquals(200, me("valid-$uid").status)

        assertEquals(401, me("unverified-$uid").status)
        assertEquals(401, client.send(HttpRequest.GET<Any>("/users").bearerAuth("unverified-$uid")).status)
    }

    @Test
    fun `an unverified token for an unknown uid gets 401`() {
        assertEquals(401, me("unverified-${UUID.randomUUID()}").status)
    }
}
