package com.clientintake.coreapi.auth

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clientintake.coreapi.auth.provisioning.IdentityAdmin
import com.clientintake.coreapi.auth.provisioning.UserProvisioning
import com.clientintake.coreapi.db.jooq.tables.references.APP_USER
import com.clientintake.coreapi.db.migrate
import com.clientintake.coreapi.support.Fixtures
import com.clientintake.coreapi.support.connect
import com.clientintake.coreapi.support.postgresContainer
import com.clientintake.coreapi.support.send
import io.micronaut.http.HttpRequest
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.slf4j.LoggerFactory
import java.util.UUID

/** Token-to-user mapping, disabled users, firm scoping, and roles over HTTP, with [FakeTokenVerifier] and a real database. */
@Tag("integration")
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AuthIntegrationTest : TestPropertyProvider {
    private val postgres = postgresContainer()

    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    @Inject
    lateinit var dsl: DSLContext

    private val fixtures by lazy { Fixtures(dsl) }

    override fun getProperties(): Map<String, String> {
        postgres.start()
        postgres.connect().use { migrate(it) }
        return mapOf(
            "datasources.default.url" to postgres.jdbcUrl,
            "datasources.default.username" to postgres.username,
            "datasources.default.password" to postgres.password,
        )
    }

    @AfterAll
    fun stop() = postgres.stop()

    private fun get(
        path: String,
        uid: String,
    ) = client.send(HttpRequest.GET<Any>(path).bearerAuth("valid-$uid"))

    @Test
    fun `me returns id, name, email, role, firm, and LSO number`() {
        val firm = fixtures.firm()
        val uid = UUID.randomUUID().toString()
        val id = fixtures.lawyer(firm, uid)
        val email =
            dsl
                .select(APP_USER.EMAIL)
                .from(APP_USER)
                .where(APP_USER.ID.eq(id))
                .fetchSingle()
                .value1()

        val response = get("/auth/me", uid)

        assertEquals(200, response.status)
        assertEquals(
            """{"id":"$id","name":"Test Lawyer","email":"$email","role":"lawyer",""" +
                """"firm":{"id":"$firm","name":"Test Firm"},"lsoNumber":"12345A"}""",
            response.body,
        )
    }

    @Test
    fun `me for staff has no LSO number`() {
        val uid = UUID.randomUUID().toString()
        fixtures.staff(fixtures.firm(), uid)

        val response = get("/auth/me", uid)

        assertEquals(200, response.status)
        assertFalse(response.body.contains("lsoNumber\":\""), response.body)
    }

    @Test
    fun `a valid token for a uid with no local user returns 401`() {
        assertEquals(401, get("/auth/me", "no-such-uid").status)
    }

    @Test
    fun `a disabled user is refused even with an unexpired token`() {
        val uid = UUID.randomUUID().toString()
        val id = fixtures.staff(fixtures.firm(), uid)
        assertEquals(200, get("/auth/me", uid).status)

        dsl
            .update(APP_USER)
            .set(APP_USER.DISABLED_AT, DSL.currentOffsetDateTime())
            .where(APP_USER.ID.eq(id))
            .execute()

        assertEquals(401, get("/auth/me", uid).status)
    }

    @Test
    fun `disabling through provisioning rejects the user's next request`() {
        val uid = UUID.randomUUID().toString()
        val id = fixtures.staff(fixtures.firm(), uid)
        val email =
            dsl
                .select(APP_USER.EMAIL)
                .from(APP_USER)
                .where(APP_USER.ID.eq(id))
                .fetchSingle()
                .value1()!!
        assertEquals(200, get("/auth/me", uid).status)

        UserProvisioning(dsl, NoOpIdentityAdmin).disable(email)

        assertEquals(401, get("/auth/me", uid).status)
    }

    @Test
    fun `a resource belonging to another firm returns 403`() {
        val uid = UUID.randomUUID().toString()
        val myFirm = fixtures.firm()
        fixtures.staff(myFirm, uid)
        val mine = fixtures.submission(myFirm)
        val theirs = fixtures.submission(fixtures.firm())

        assertEquals(200, get("/test/secured/submissions/$mine", uid).status)
        val other = get("/test/secured/submissions/$theirs", uid)
        assertEquals(403, other.status)
        assertEquals("""{"error":{"code":"FORBIDDEN","message":"Belongs to another firm"}}""", other.body)
        assertEquals(404, get("/test/secured/submissions/${UUID.randomUUID()}", uid).status)
    }

    @Test
    fun `lawyer-only actions return 403 for staff`() {
        val firm = fixtures.firm()
        val staffUid = UUID.randomUUID().toString()
        val lawyerUid = UUID.randomUUID().toString()
        fixtures.staff(firm, staffUid)
        fixtures.lawyer(firm, lawyerUid)

        val refused = get("/test/secured/lawyer-only", staffUid)
        assertEquals(403, refused.status)
        assertEquals("""{"error":{"code":"FORBIDDEN","message":"This action requires the lawyer role"}}""", refused.body)
        assertEquals(200, get("/test/secured/lawyer-only", lawyerUid).status)
    }

    @Test
    fun `rejected tokens are logged by reason only, never the token`() {
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        root.addAppender(appender)
        try {
            get("/auth/me", "secret-token-value")
            client.send(HttpRequest.GET<Any>("/auth/me").bearerAuth("another-secret-token"))
        } finally {
            root.detachAppender(appender)
        }

        val text = appender.list.joinToString("\n") { "${it.formattedMessage} ${it.keyValuePairs.orEmpty()}" }
        assertFalse(text.contains("secret-token"), text)
        val reasons =
            appender.list.filter { it.formattedMessage == "Bearer token rejected" }.map { e ->
                e.keyValuePairs
                    .first {
                        it.key ==
                            "reason"
                    }.value
            }
        assertEquals(listOf("NO_ACTIVE_USER", "INVALID"), reasons)
    }

    private object NoOpIdentityAdmin : IdentityAdmin {
        override fun createUser(
            email: String,
            name: String,
            password: String,
        ) = error("not used")

        override fun deleteUser(uid: String) = Unit

        override fun disableUser(uid: String) = Unit
    }
}
