package com.clientintake.coreapi.users

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.db.jooq.enums.UserRole
import com.clientintake.coreapi.db.jooq.enums.UserStatus
import com.clientintake.coreapi.db.jooq.tables.records.AppUserRecord
import com.clientintake.coreapi.db.jooq.tables.references.APP_USER
import com.clientintake.coreapi.support.FakeIdentityAdmin
import com.clientintake.coreapi.support.Fixtures
import com.clientintake.coreapi.support.TestPostgres
import com.clientintake.coreapi.support.TestResponse
import com.clientintake.coreapi.support.send
import io.micronaut.http.HttpRequest
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.slf4j.LoggerFactory
import java.time.OffsetDateTime
import java.util.UUID

private const val SIGN_UP_NAME = "Quentin Signup"

/** GET /users/pending, POST /users/:id/approve and /reject over HTTP, with [FakeIdentityAdmin] for Firebase (PRI-63). */
@Tag("integration")
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UserApprovalIntegrationTest : TestPropertyProvider {
    private val database = TestPostgres.migratedDatabase()

    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    @Inject
    lateinit var dsl: DSLContext

    @Inject
    lateinit var jsonMapper: JsonMapper

    @Inject
    lateinit var auditLog: AuditLog

    @Inject
    lateinit var identity: FakeIdentityAdmin

    private val fixtures by lazy { Fixtures(dsl) }

    override fun getProperties(): Map<String, String> = database.properties()

    @AfterEach
    fun firebaseBack() {
        identity.failing = false
    }

    /** A firm with a signed-in lawyer, and one pending sign-up. Each instance is an isolated tenant. */
    private inner class Firm {
        val id = fixtures.firm()
        val lawyerUid = UUID.randomUUID().toString()
        val lawyer = fixtures.lawyer(id, lawyerUid)
        val signUpUid = UUID.randomUUID().toString()
        val signUp = fixtures.registeredUser(id, UserStatus.PENDING, signUpUid, SIGN_UP_NAME)

        fun approve(
            body: String,
            target: UUID = signUp,
        ) = client.send(HttpRequest.POST("/users/$target/approve", body).bearerAuth("valid-$lawyerUid"))

        fun reject(target: UUID = signUp) = client.send(HttpRequest.POST("/users/$target/reject", "").bearerAuth("valid-$lawyerUid"))

        fun pending(query: String = "") = client.send(HttpRequest.GET<Any>("/users/pending?$query").bearerAuth("valid-$lawyerUid"))

        fun events(target: UUID = signUp) = auditLog.eventsFor(dsl, id, AuditEntity.APP_USER, target)
    }

    private fun row(id: UUID): AppUserRecord = dsl.selectFrom(APP_USER).where(APP_USER.ID.eq(id)).fetchSingle()

    private fun json(response: TestResponse): JsonNode = jsonMapper.readValue(response.body, JsonNode::class.java)!!

    private fun me(uid: String) = client.send(HttpRequest.GET<Any>("/auth/me").bearerAuth("valid-$uid"))

    private fun assertError(
        status: Int,
        code: String,
        response: TestResponse,
    ) {
        assertEquals(status, response.status, response.body)
        assertEquals(code, json(response).get("error")!!.get("code")!!.stringValue, response.body)
    }

    private fun fieldsOf(response: TestResponse) =
        json(response)
            .get("error")!!
            .get("fields")!!
            .values()
            .map { it.get("field")!!.stringValue }

    // --- Who may call what, on which user ---

    enum class Caller { LAWYER, STAFF, PENDING_USER, NO_TOKEN, OTHER_FIRM_LAWYER }

    enum class Endpoint { LIST, APPROVE, REJECT }

    /** Every caller × target status × endpoint, and the expected status and error code (null on success). */
    fun accessCases(): List<Arguments> =
        Caller.entries.flatMap { caller ->
            listOf(UserStatus.PENDING, UserStatus.ACTIVE, UserStatus.REJECTED).flatMap { target ->
                Endpoint.entries.map { endpoint ->
                    val (status, code) =
                        when (caller) {
                            Caller.NO_TOKEN -> 401 to "UNAUTHENTICATED"
                            Caller.PENDING_USER -> 403 to "ACCOUNT_PENDING"
                            Caller.STAFF -> 403 to "FORBIDDEN"
                            Caller.OTHER_FIRM_LAWYER -> if (endpoint == Endpoint.LIST) 200 to null else 403 to "FORBIDDEN"
                            Caller.LAWYER ->
                                when {
                                    endpoint == Endpoint.LIST -> 200 to null
                                    target == UserStatus.PENDING -> 200 to null
                                    // A repeat reject retries the Firebase step only.
                                    endpoint == Endpoint.REJECT && target == UserStatus.REJECTED -> 200 to null
                                    else -> 409 to "INVALID_STATE"
                                }
                        }
                    Arguments.of(caller, target, endpoint, status, code)
                }
            }
        }

    @ParameterizedTest(name = "{0} {2} on a {1} user: {3} {4}")
    @MethodSource("accessCases")
    fun `only a lawyer of the user's firm may list, approve, or reject, and only pending users`(
        caller: Caller,
        target: UserStatus,
        endpoint: Endpoint,
        status: Int,
        code: String?,
    ) {
        val firm = fixtures.firm()
        val targetId =
            if (target == UserStatus.ACTIVE) fixtures.staff(firm) else fixtures.registeredUser(firm, target, name = SIGN_UP_NAME)
        val uid = UUID.randomUUID().toString()
        when (caller) {
            Caller.LAWYER -> fixtures.lawyer(firm, uid)
            Caller.STAFF -> fixtures.staff(firm, uid)
            Caller.PENDING_USER -> fixtures.registeredUser(firm, UserStatus.PENDING, uid)
            Caller.OTHER_FIRM_LAWYER -> fixtures.lawyer(fixtures.firm(), uid)
            Caller.NO_TOKEN -> Unit
        }
        val request =
            when (endpoint) {
                Endpoint.LIST -> HttpRequest.GET("/users/pending")
                Endpoint.APPROVE -> HttpRequest.POST("/users/$targetId/approve", """{"role":"staff"}""")
                Endpoint.REJECT -> HttpRequest.POST("/users/$targetId/reject", "")
            }
        if (caller != Caller.NO_TOKEN) request.bearerAuth("valid-$uid")
        val before = row(targetId)

        val response = client.send(request)

        if (code != null) {
            assertError(status, code, response)
            assertEquals(before.status, row(targetId).status)
            return
        }
        assertEquals(status, response.status, response.body)
        if (endpoint == Endpoint.LIST) {
            val listed = json(response).get("items")!!.values().map { it.get("id")!!.stringValue }
            val expected = if (caller == Caller.LAWYER && target == UserStatus.PENDING) listOf(targetId.toString()) else emptyList()
            assertEquals(expected, listed)
        }
    }

    @Test
    fun `an unknown user is 404`() {
        val firm = Firm()
        assertError(404, "NOT_FOUND", firm.approve("""{"role":"staff"}""", UUID.randomUUID()))
        assertError(404, "NOT_FOUND", firm.reject(UUID.randomUUID()))
    }

    @Test
    fun `a lawyer can't approve or reject themselves`() {
        val firm = Firm()

        assertError(409, "INVALID_STATE", firm.approve("""{"role":"lawyer","lsoNumber":"99999Z"}""", firm.lawyer))
        assertError(409, "INVALID_STATE", firm.reject(firm.lawyer))
        assertEquals(UserStatus.ACTIVE, row(firm.lawyer).status)
        assertEquals(emptyList<Any>(), firm.events(firm.lawyer))
    }

    // --- Approve ---

    @Test
    fun `approving as staff makes the user active with no LSO number, verifies their email, and lets them in`() {
        val firm = Firm()

        val response = firm.approve("""{"role":"staff","lsoNumber":"ignored"}""")

        assertEquals(200, response.status, response.body)
        val body = json(response)
        assertEquals(firm.signUp.toString(), body.get("id")!!.stringValue)
        assertEquals(SIGN_UP_NAME, body.get("name")!!.stringValue)
        assertEquals("staff", body.get("role")!!.stringValue)
        assertNull(body.get("lsoNumber"))
        val row = row(firm.signUp)
        assertEquals(UserStatus.ACTIVE, row.status)
        assertEquals(UserRole.STAFF, row.role)
        assertNull(row.lsoNumber)
        assertEquals(firm.lawyer, row.approvedBy)
        assertNotNull(row.approvedAt)
        assertEquals(listOf(firm.signUpUid), identity.verified.filter { it == firm.signUpUid })
        val me = me(firm.signUpUid)
        assertEquals(200, me.status, me.body)
        assertEquals("staff", json(me).get("role")!!.stringValue)
    }

    @Test
    fun `approving as lawyer stores the trimmed LSO number and they sign in as a lawyer`() {
        val firm = Firm()

        val response = firm.approve("""{"role":"lawyer","lsoNumber":"  54321B "}""")

        assertEquals(200, response.status, response.body)
        assertEquals("54321B", json(response).get("lsoNumber")!!.stringValue)
        assertEquals("54321B", row(firm.signUp).lsoNumber)
        val me = json(me(firm.signUpUid))
        assertEquals("lawyer", me.get("role")!!.stringValue)
        assertEquals("54321B", me.get("lsoNumber")!!.stringValue)
    }

    @Test
    fun `approving as lawyer needs an LSO number`() {
        val firm = Firm()

        for (body in listOf("""{"role":"lawyer"}""", """{"role":"lawyer","lsoNumber":"  "}""")) {
            val response = firm.approve(body)
            assertError(422, "VALIDATION_FAILED", response)
            assertEquals(listOf("lsoNumber"), fieldsOf(response))
        }
        assertEquals(UserStatus.PENDING, row(firm.signUp).status)
        assertEquals(emptyList<Any>(), firm.events())
    }

    @Test
    fun `approving needs a known role`() {
        val firm = Firm()

        for (body in listOf("{}", """{"role":"admin"}""", """{"role":"LAWYER","lsoNumber":"1"}""")) {
            val response = firm.approve(body)
            assertError(422, "VALIDATION_FAILED", response)
            assertEquals(listOf("role"), fieldsOf(response))
        }
    }

    @Test
    fun `approval writes one user_approved event holding only the role`() {
        val firm = Firm()

        assertEquals(200, firm.approve("""{"role":"lawyer","lsoNumber":"54321B"}""").status)

        val event = firm.events().single()
        assertEquals(AuditAction.USER_APPROVED, event.action)
        assertEquals(firm.lawyer, event.actorId)
        assertEquals(mapOf("role" to "lawyer"), jsonMapper.readValue(event.metadata.data(), Map::class.java))
    }

    @Test
    fun `if Firebase fails, approval saves nothing and answers 502`() {
        val firm = Firm()
        identity.failing = true

        assertError(502, "IDENTITY_UPDATE_FAILED", firm.approve("""{"role":"staff"}"""))

        val row = row(firm.signUp)
        assertEquals(UserStatus.PENDING, row.status)
        assertNull(row.role)
        assertNull(row.approvedAt)
        assertEquals(emptyList<Any>(), firm.events())

        identity.failing = false
        assertEquals(200, firm.approve("""{"role":"staff"}""").status)
    }

    // --- Reject ---

    @Test
    fun `rejecting keeps the user as rejected, disables their Firebase account, and refuses their next request`() {
        val firm = Firm()

        val response = firm.reject()

        assertEquals(200, response.status, response.body)
        assertEquals("rejected", json(response).get("status")!!.stringValue)
        assertEquals(UserStatus.REJECTED, row(firm.signUp).status)
        assertEquals(listOf(firm.signUpUid), identity.disabled.filter { it == firm.signUpUid })
        assertError(401, "UNAUTHENTICATED", me(firm.signUpUid))
        val event = firm.events().single()
        assertEquals(AuditAction.USER_REJECTED, event.action)
        assertEquals(firm.lawyer, event.actorId)
        assertEquals("{}", event.metadata.data().replace(" ", ""))
    }

    @Test
    fun `if Firebase fails, the user stays rejected, the answer is 502, and a retry finishes the job`() {
        val firm = Firm()
        identity.failing = true

        assertError(502, "IDENTITY_UPDATE_FAILED", firm.reject())

        assertEquals(UserStatus.REJECTED, row(firm.signUp).status)
        assertError(401, "UNAUTHENTICATED", me(firm.signUpUid))
        assertFalse(identity.disabled.contains(firm.signUpUid))

        identity.failing = false
        assertEquals(200, firm.reject().status)
        assertEquals(listOf(firm.signUpUid), identity.disabled.filter { it == firm.signUpUid })
        assertEquals(1, firm.events().size, "the retry writes no second event")
    }

    // --- Pending list ---

    @Test
    fun `the pending list runs oldest first, with id, name, email, and registeredAt, through every page`() {
        val firm = Firm()
        val start = OffsetDateTime.parse("2026-01-01T00:00:00Z")
        val older = fixtures.registeredUser(firm.id, UserStatus.PENDING, name = "Older")
        val newer = fixtures.registeredUser(firm.id, UserStatus.PENDING, name = "Newer")
        fixtures.registeredUser(firm.id, UserStatus.REJECTED, name = "Rejected")
        fixtures.staff(firm.id, name = "Active")
        listOf(older to 0L, firm.signUp to 1L, newer to 2L).forEach { (id, days) ->
            dsl
                .update(APP_USER)
                .set(APP_USER.CREATED_AT, start.plusDays(days))
                .where(APP_USER.ID.eq(id))
                .execute()
        }

        val first = json(firm.pending("limit=2"))
        val second = json(firm.pending("limit=2&cursor=${first.get("nextCursor")!!.stringValue}"))

        val firstItems = first.get("items")!!.values().toList()
        assertEquals(listOf(older, firm.signUp).map { it.toString() }, firstItems.map { it.get("id")!!.stringValue })
        assertEquals(listOf(newer.toString()), second.get("items")!!.values().map { it.get("id")!!.stringValue })
        assertNull(second.get("nextCursor"))
        val item = firstItems[1]
        assertEquals(setOf("id", "name", "email", "registeredAt"), item.entries().map { it.key }.toSet())
        assertEquals(SIGN_UP_NAME, item.get("name")!!.stringValue)
        assertEquals("${firm.signUpUid}@example.test", item.get("email")!!.stringValue)
        assertEquals(start.plusDays(1).toInstant(), OffsetDateTime.parse(item.get("registeredAt")!!.stringValue).toInstant())
    }

    @Test
    fun `a bad page parameter is 422 per parameter`() {
        val response = Firm().pending("limit=0&cursor=nope")
        assertError(422, "VALIDATION_FAILED", response)
        assertEquals(listOf("limit", "cursor"), fieldsOf(response))
    }

    // --- No client data ---

    @Test
    fun `approve and reject log and audit no name, email, or LSO number`() {
        val firm = Firm()
        val other = fixtures.registeredUser(firm.id, UserStatus.PENDING, "logcheck-${UUID.randomUUID()}", SIGN_UP_NAME)
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        root.addAppender(appender)
        try {
            assertEquals(200, firm.approve("""{"role":"lawyer","lsoNumber":"LSO77777"}""").status)
            identity.failing = true
            assertEquals(502, firm.reject(other).status)
        } finally {
            identity.failing = false
            root.detachAppender(appender)
        }

        val logs =
            appender.list.joinToString("\n") {
                "${it.formattedMessage} ${it.keyValuePairs.orEmpty()} ${it.mdcPropertyMap} ${it.throwableProxy?.message}"
            }
        val audit = (firm.events() + firm.events(other)).joinToString { "${it.metadata}" }
        assertNotNull(logs.takeIf { it.contains("user approved") }, logs)
        for (text in listOf(logs, audit)) {
            assertFalse(text.contains("example.test", ignoreCase = true), text)
            assertFalse(text.contains(SIGN_UP_NAME, ignoreCase = true), text)
            assertFalse(text.contains("LSO77777"), text)
        }
    }
}
