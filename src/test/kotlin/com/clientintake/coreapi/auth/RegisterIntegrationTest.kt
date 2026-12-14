package com.clientintake.coreapi.auth

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.db.P0_FIRM_ID
import com.clientintake.coreapi.db.jooq.enums.UserStatus
import com.clientintake.coreapi.db.jooq.tables.references.APP_USER
import com.clientintake.coreapi.db.seedP0Firm
import com.clientintake.coreapi.support.Fixtures
import com.clientintake.coreapi.support.TestPostgres
import com.clientintake.coreapi.support.TestResponse
import com.clientintake.coreapi.support.fakeTokenEmail
import com.clientintake.coreapi.support.send
import io.micronaut.http.HttpRequest
import io.micronaut.http.MediaType
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.LoggerFactory
import java.util.UUID

private const val NAME = "Robin Signup"

/** `POST /auth/register` (PRI-62) over HTTP, with [com.clientintake.coreapi.support.FakeTokenVerifier] and a real database. */
@Tag("integration")
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RegisterIntegrationTest : TestPropertyProvider {
    private val database = TestPostgres.migratedDatabase()

    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    @Inject
    lateinit var dsl: DSLContext

    @Inject
    lateinit var auditLog: AuditLog

    private val fixtures by lazy { Fixtures(dsl) }

    override fun getProperties(): Map<String, String> {
        database.connect().use { seedP0Firm(it, "Test Firm") }
        return database.properties()
    }

    private fun register(
        token: String?,
        body: String = """{"name":"$NAME"}""",
    ): TestResponse {
        val request = HttpRequest.POST("/auth/register", body).contentType(MediaType.APPLICATION_JSON_TYPE)
        return client.send(if (token == null) request else request.bearerAuth(token))
    }

    private fun uid() = UUID.randomUUID().toString()

    private fun userByUid(uid: String) = dsl.selectFrom(APP_USER).where(APP_USER.FIREBASE_UID.eq(uid)).fetchOne()

    private fun assertError(
        status: Int,
        code: String,
        response: TestResponse,
    ) {
        assertEquals(status, response.status, response.body)
        assertEquals(code, Regex("\"code\":\"([A-Z_]+)\"").find(response.body)?.groupValues?.get(1), response.body)
    }

    @Test
    fun `registering creates a pending user in the P0 firm with the token's email`() {
        val uid = uid()

        val response = register("valid-$uid", """{"name":"  $NAME  "}""")

        assertEquals(201, response.status, response.body)
        assertEquals("""{"status":"pending"}""", response.body)
        val user = userByUid(uid)!!
        assertEquals(P0_FIRM_ID, user.firmId)
        assertEquals(UserStatus.PENDING, user.status)
        assertEquals(fakeTokenEmail(uid), user.email)
        assertEquals(NAME, user.name)
        assertNull(user.role)
        assertNull(user.lsoNumber)
        assertNull(user.approvedAt)
        assertNull(user.approvedBy)
    }

    @Test
    fun `registering writes one user_registered event with no metadata`() {
        val uid = uid()

        assertEquals(201, register("valid-$uid").status)

        val id = userByUid(uid)!!.id!!
        val event = auditLog.eventsFor(dsl, P0_FIRM_ID, AuditEntity.APP_USER, id).single()
        assertEquals(AuditAction.USER_REGISTERED, event.action)
        assertEquals(id, event.actorId)
        assertEquals("{}", event.metadata.data())
    }

    @Test
    fun `the user isn't created when the audit event can't be written`() {
        val uid = "fail-audit-${uid()}"
        // Test-only trigger: refuses this user's audit event, as a failure inside the transaction would.
        dsl.execute(
            """
            CREATE OR REPLACE FUNCTION test_fail_register_audit() RETURNS trigger AS ${'$'}${'$'}
            BEGIN
                IF EXISTS (SELECT 1 FROM app_user WHERE id = NEW.entity_id AND firebase_uid LIKE 'fail-audit-%') THEN
                    RAISE EXCEPTION 'simulated audit failure';
                END IF;
                RETURN NEW;
            END ${'$'}${'$'} LANGUAGE plpgsql;
            CREATE OR REPLACE TRIGGER test_fail_register_audit BEFORE INSERT ON audit_log
                FOR EACH ROW EXECUTE FUNCTION test_fail_register_audit();
            """,
        )

        assertEquals(500, register("valid-$uid").status)

        assertNull(userByUid(uid))
    }

    @Test
    fun `registering again while pending returns 200 and creates nothing`() {
        val uid = uid()
        assertEquals(201, register("valid-$uid").status)

        val again = register("valid-$uid", """{"name":"Another Name"}""")

        assertEquals(200, again.status, again.body)
        assertEquals("""{"status":"pending"}""", again.body)
        assertEquals(1, dsl.fetchCount(APP_USER, APP_USER.FIREBASE_UID.eq(uid)))
        val id = userByUid(uid)!!.id!!
        assertEquals(NAME, userByUid(uid)!!.name)
        assertEquals(1, auditLog.eventsFor(dsl, P0_FIRM_ID, AuditEntity.APP_USER, id).size)
    }

    @Test
    fun `an email already registered under another uid returns 409 ALREADY_REGISTERED`() {
        val uid = uid()
        // The same address, differently cased, belongs to another account.
        dsl
            .update(APP_USER)
            .set(APP_USER.EMAIL, fakeTokenEmail(uid).uppercase())
            .where(APP_USER.ID.eq(fixtures.staff(fixtures.firm())))
            .execute()

        assertError(409, "ALREADY_REGISTERED", register("valid-$uid"))
        assertNull(userByUid(uid))
    }

    @Test
    fun `an active user registering returns 409 ALREADY_REGISTERED`() {
        val uid = uid()
        fixtures.lawyer(fixtures.firm(), uid)

        assertError(409, "ALREADY_REGISTERED", register("valid-$uid"))
    }

    @Test
    fun `a rejected user registering again returns 403`() {
        val uid = uid()
        fixtures.registeredUser(P0_FIRM_ID, UserStatus.REJECTED, uid)

        assertError(403, "FORBIDDEN", register("valid-$uid"))
        assertEquals(UserStatus.REJECTED, userByUid(uid)!!.status)
    }

    @Test
    fun `a disabled user registering again returns 403`() {
        val uid = uid()
        val id = fixtures.registeredUser(P0_FIRM_ID, UserStatus.PENDING, uid)
        dsl
            .update(APP_USER)
            .set(APP_USER.DISABLED_AT, DSL.currentOffsetDateTime())
            .where(APP_USER.ID.eq(id))
            .execute()

        assertError(403, "FORBIDDEN", register("valid-$uid"))
    }

    @Test
    fun `an unverified email is accepted at registration`() {
        val uid = uid()

        assertEquals(201, register("unverified-$uid").status)

        assertEquals(UserStatus.PENDING, userByUid(uid)!!.status)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "expired", "revoked", "garbage"])
    fun `a missing or refused token returns 401`(token: String) {
        assertError(401, "UNAUTHENTICATED", register(token.ifEmpty { null }))
    }

    @Test
    fun `a token with no email returns 401`() {
        val uid = uid()

        assertError(401, "UNAUTHENTICATED", register("no-email-$uid"))
        assertNull(userByUid(uid))
    }

    @ParameterizedTest
    @ValueSource(strings = ["{}", """{"name":null}""", """{"name":""}""", """{"name":"   "}""", "LONG"])
    fun `a missing, blank, or too long name returns 422 on name`(body: String) {
        val uid = uid()
        val payload = if (body == "LONG") """{"name":"${"x".repeat(201)}"}""" else body

        val response = register("valid-$uid", payload)

        assertEquals(422, response.status, response.body)
        assertEquals(
            """{"error":{"code":"VALIDATION_FAILED","message":"Request validation failed",""" +
                """"fields":[{"field":"name","message":"must be 1 to 200 characters"}]}}""",
            response.body,
        )
        assertNull(userByUid(uid))
    }

    @Test
    fun `a 200 character name is accepted`() {
        assertEquals(201, register("valid-${uid()}", """{"name":"${"x".repeat(200)}"}""").status)
    }

    @Test
    fun `the token is checked before the body`() {
        assertError(401, "UNAUTHENTICATED", register(null, "{}"))
    }

    @Test
    fun `registration logs and audits no email or name`() {
        val uid = "logcheck-${uid()}"
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        root.addAppender(appender)
        try {
            assertEquals(201, register("valid-$uid").status)
            assertEquals(200, register("valid-$uid").status)
            assertError(403, "ACCOUNT_PENDING", client.send(HttpRequest.GET<Any>("/auth/me").bearerAuth("valid-$uid")))
        } finally {
            root.detachAppender(appender)
        }

        val logs =
            appender.list.joinToString("\n") {
                "${it.formattedMessage} ${it.keyValuePairs.orEmpty()} ${it.mdcPropertyMap} ${it.throwableProxy?.message}"
            }
        val id = userByUid(uid)!!.id!!
        val audit = auditLog.eventsFor(dsl, P0_FIRM_ID, AuditEntity.APP_USER, id).joinToString { "${it.metadata}" }
        for (text in listOf(logs, audit)) {
            assertFalse(text.contains("example.test", ignoreCase = true), text)
            assertFalse(text.contains(NAME, ignoreCase = true), text)
        }
        assertFalse(logs.contains(uid), "the Firebase uid isn't logged either")
    }
}
