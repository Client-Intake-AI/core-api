package com.clientintake.coreapi.guard

import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.db.jooq.enums.ConflictResolution
import com.clientintake.coreapi.db.jooq.enums.ConflictStatus
import com.clientintake.coreapi.db.jooq.enums.DraftStatus
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.AUTHORIZED
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.CERTIFIED
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.CONFLICT_REVIEW
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.DECLINED
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.DRAFTED
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_MATCH
import com.clientintake.coreapi.db.jooq.tables.references.LAWYER_AUTHORIZATION
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.db.migrate
import com.clientintake.coreapi.error.ErrorBody
import com.clientintake.coreapi.error.ErrorResponse
import com.clientintake.coreapi.error.FieldError
import com.clientintake.coreapi.support.Fixtures
import com.clientintake.coreapi.support.GatedTestEndpoints
import com.clientintake.coreapi.support.TestResponse
import com.clientintake.coreapi.support.connect
import com.clientintake.coreapi.support.postgresContainer
import com.clientintake.coreapi.support.send
import io.micronaut.http.HttpRequest
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.json.JsonMapper
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * [GatedEndpointGuard] over HTTP, through [GatedTestEndpoints], with [FakeTokenVerifier] and a real database: the
 * LLD §9.2 matrix, the LLD §9.1 check order, the error shape, row locking, and rollback.
 */
@Tag("integration")
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GatedEndpointGuardIntegrationTest : TestPropertyProvider {
    private val postgres = postgresContainer()

    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    @Inject
    lateinit var dsl: DSLContext

    @Inject
    lateinit var auditLog: AuditLog

    @Inject
    lateinit var jsonMapper: JsonMapper

    @Inject
    lateinit var endpoints: GatedTestEndpoints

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

    /**
     * A firm with a signed-in lawyer and one submission in [status] that meets every endpoint's stored-state
     * preconditions: the conflict check is `resolved`, a lawyer authorized it, and its only draft is completed and
     * certified.
     */
    private inner class Scenario(
        status: SubmissionStatus,
    ) {
        val firm = fixtures.firm()
        val uid = UUID.randomUUID().toString()
        val lawyer = fixtures.lawyer(firm, uid)
        val submission = fixtures.submission(firm, status)
        val draft = fixtures.draft(submission, status = DraftStatus.COMPLETED)

        init {
            setConflictStatus(ConflictStatus.RESOLVED)
            fixtures.authorization(submission, lawyer)
            fixtures.certification(draft, lawyer)
        }

        fun setConflictStatus(conflictStatus: ConflictStatus) {
            dsl
                .update(SUBMISSION)
                .set(SUBMISSION.CONFLICT_STATUS, conflictStatus)
                .where(SUBMISSION.ID.eq(submission))
                .execute()
        }

        /** A current match on this submission with [resolution] (null: unresolved). */
        fun match(
            resolution: ConflictResolution?,
            superseded: Boolean = false,
        ) {
            val match = fixtures.conflictMatch(submission, fixtures.conflictRecord(firm, lawyer, fileNumber = UUID.randomUUID().toString()))
            dsl
                .update(CONFLICT_MATCH)
                .set(CONFLICT_MATCH.RESOLUTION, resolution)
                .set(CONFLICT_MATCH.RESOLVED_BY, resolution?.let { lawyer })
                .set(CONFLICT_MATCH.RESOLVED_AT, resolution?.let { OffsetDateTime.now() })
                .set(CONFLICT_MATCH.SUPERSEDED_AT, if (superseded) OffsetDateTime.now() else null)
                .where(CONFLICT_MATCH.ID.eq(match))
                .execute()
        }

        /** The path ID [endpoint] takes: the draft for certify and download, the submission otherwise. */
        fun target(endpoint: GatedEndpoint) = if (endpoint.targetsDraft) draft else submission

        fun call(
            endpoint: GatedEndpoint,
            body: String = "{}",
            id: UUID = target(endpoint),
            token: String? = "valid-$uid",
        ): TestResponse {
            val request = HttpRequest.POST("/test/gated/${endpoint.name.lowercase()}/$id", body)
            return client.send(if (token == null) request else request.bearerAuth(token))
        }

        fun status() =
            dsl
                .select(SUBMISSION.STATUS)
                .from(SUBMISSION)
                .where(SUBMISSION.ID.eq(submission))
                .fetchSingle()
                .value1()

        fun authorizations() = dsl.fetchCount(LAWYER_AUTHORIZATION, LAWYER_AUTHORIZATION.SUBMISSION_ID.eq(submission))

        fun events() = auditLog.eventsFor(dsl, firm, AuditEntity.SUBMISSION, submission)

        fun handlerRuns() = endpoints.handlerRuns[submission]?.get() ?: 0
    }

    /** Asserts the status and the whole body: the shared error shape with [code] and, for 422, [fields]. */
    private fun assertError(
        status: Int,
        code: String,
        response: TestResponse,
        fields: List<FieldError>? = null,
    ) {
        assertEquals(status, response.status, response.body)
        val error = jsonMapper.readValue(response.body, ErrorResponse::class.java)!!.error
        assertEquals(ErrorBody(code, error.message, fields), error, response.body)
    }

    // The LLD §9.2 matrix, every cell

    @ParameterizedTest(name = "{0} in {1}: allowed = {2}")
    @MethodSource("com.clientintake.coreapi.guard.GatedEndpointMatrixTest#cells")
    fun `every cell of the status matrix is enforced over HTTP`(
        endpoint: GatedEndpoint,
        status: SubmissionStatus,
        allowed: Boolean,
    ) {
        val s = Scenario(status)

        val response = s.call(endpoint)

        if (allowed) {
            assertEquals(200, response.status, response.body)
            assertEquals(1, s.handlerRuns())
        } else {
            assertError(409, "INVALID_STATE", response)
            assertEquals(0, s.handlerRuns())
            assertEquals(1, s.authorizations(), "nothing written")
        }
    }

    // Check order (LLD §9.1)

    @Test
    fun `a request without a valid token is 401`() {
        val s = Scenario(CONFLICT_REVIEW)

        assertError(401, "UNAUTHENTICATED", s.call(GatedEndpoint.AUTHORIZE, token = null))
        assertError(401, "UNAUTHENTICATED", s.call(GatedEndpoint.AUTHORIZE, token = "expired"))
    }

    @Test
    fun `another firm's submission in a status that doesn't allow the endpoint is 403, not 409`() {
        val s = Scenario(SubmissionStatus.NEW)
        val other = Scenario(CONFLICT_REVIEW)

        assertError(403, "FORBIDDEN", other.call(GatedEndpoint.AUTHORIZE, id = s.submission))
        assertEquals(0, s.handlerRuns())
    }

    @Test
    fun `another firm's draft is 403`() {
        val s = Scenario(DRAFTED)
        val other = Scenario(DRAFTED)

        assertError(403, "FORBIDDEN", other.call(GatedEndpoint.CERTIFY, id = s.draft))
    }

    @Test
    fun `an unknown submission or draft is 404`() {
        val s = Scenario(CONFLICT_REVIEW)

        assertError(404, "NOT_FOUND", s.call(GatedEndpoint.AUTHORIZE, id = UUID.randomUUID()))
        assertError(404, "NOT_FOUND", s.call(GatedEndpoint.CERTIFY, id = UUID.randomUUID()))
    }

    @Test
    fun `staff get 403 on lawyer-only endpoints, before the status check`() {
        val s = Scenario(SubmissionStatus.NEW)
        val staffUid = UUID.randomUUID().toString()
        fixtures.staff(s.firm, staffUid)

        for (endpoint in listOf(GatedEndpoint.RESOLVE_CONFLICT, GatedEndpoint.AUTHORIZE, GatedEndpoint.CERTIFY)) {
            assertError(403, "FORBIDDEN", s.call(endpoint, token = "valid-$staffUid"))
        }
    }

    @Test
    fun `staff may use draft and download`() {
        val drafted = Scenario(DRAFTED)
        val certified = Scenario(CERTIFIED)
        val staffUids = listOf(drafted, certified).map { s -> UUID.randomUUID().toString().also { fixtures.staff(s.firm, it) } }

        assertEquals(200, drafted.call(GatedEndpoint.DRAFT, token = "valid-${staffUids[0]}").status)
        assertEquals(200, certified.call(GatedEndpoint.DOWNLOAD, token = "valid-${staffUids[1]}").status)
    }

    @Test
    fun `a declined matter in an allowed status is 409 MATTER_DECLINED, not 422`() {
        val s = Scenario(CONFLICT_REVIEW)
        s.setConflictStatus(ConflictStatus.PENDING) // also fails a precondition
        s.match(ConflictResolution.DECLINE)

        assertError(409, "MATTER_DECLINED", s.call(GatedEndpoint.AUTHORIZE, """{"lsoNumber":"wrong"}"""))
        assertEquals(0, s.handlerRuns())
    }

    @Test
    fun `a declined matter blocks every gated endpoint in an allowed status`() {
        for ((endpoint, status) in listOf(
            GatedEndpoint.RESOLVE_CONFLICT to CONFLICT_REVIEW,
            GatedEndpoint.DRAFT to AUTHORIZED,
            GatedEndpoint.CERTIFY to DRAFTED,
            GatedEndpoint.DOWNLOAD to CERTIFIED,
        )) {
            val s = Scenario(status)
            s.match(ConflictResolution.DECLINE)

            assertError(409, "MATTER_DECLINED", s.call(endpoint))
        }
    }

    @Test
    fun `a status that doesn't allow the endpoint is 409 INVALID_STATE even when the matter is declined`() {
        val s = Scenario(DECLINED)
        s.match(ConflictResolution.DECLINE)

        assertError(409, "INVALID_STATE", s.call(GatedEndpoint.AUTHORIZE))
    }

    @Test
    fun `a superseded decline no longer blocks`() {
        val s = Scenario(CONFLICT_REVIEW)
        s.match(ConflictResolution.DECLINE, superseded = true)
        s.match(ConflictResolution.CONSENT)

        assertEquals(200, s.call(GatedEndpoint.AUTHORIZE).status)
    }

    // Preconditions (422)

    @Test
    fun `authorize needs a completed conflict check`() {
        for (conflictStatus in listOf(ConflictStatus.PENDING, ConflictStatus.FAILED)) {
            val s = Scenario(CONFLICT_REVIEW)
            s.setConflictStatus(conflictStatus)

            assertError(
                422,
                "PRECONDITION_FAILED",
                s.call(GatedEndpoint.AUTHORIZE),
                listOf(FieldError("conflictStatus", "the latest conflict check must have completed")),
            )
            assertEquals(0, s.handlerRuns())
        }
    }

    @Test
    fun `authorize needs every current match resolved, ignoring superseded ones`() {
        val s = Scenario(CONFLICT_REVIEW)
        s.match(null, superseded = true)
        s.match(ConflictResolution.NO_CONFLICT)
        assertEquals(200, s.call(GatedEndpoint.AUTHORIZE).status)

        val t = Scenario(CONFLICT_REVIEW)
        t.match(null)
        assertError(
            422,
            "PRECONDITION_FAILED",
            t.call(GatedEndpoint.AUTHORIZE),
            listOf(FieldError("conflictMatches", "every conflict match must be resolved")),
        )
    }

    @Test
    fun `draft needs an authorization`() {
        val s = Scenario(AUTHORIZED)
        dsl.deleteFrom(LAWYER_AUTHORIZATION).where(LAWYER_AUTHORIZATION.SUBMISSION_ID.eq(s.submission)).execute()

        assertError(
            422,
            "PRECONDITION_FAILED",
            s.call(GatedEndpoint.DRAFT),
            listOf(FieldError("authorization", "a lawyer must authorize the submission first")),
        )
    }

    @Test
    fun `download needs the requested draft to be certified`() {
        val s = Scenario(CERTIFIED)
        val uncertified = fixtures.draft(s.submission, version = 2)

        assertError(
            422,
            "PRECONDITION_FAILED",
            s.call(GatedEndpoint.DOWNLOAD, id = uncertified),
            listOf(FieldError("draft", "the draft must be certified")),
        )
        assertEquals(200, s.call(GatedEndpoint.DOWNLOAD).status)
    }

    @Test
    fun `the LSO number sent must be present and match the lawyer's profile`() {
        val s = Scenario(CONFLICT_REVIEW)

        assertError(
            422,
            "PRECONDITION_FAILED",
            s.call(GatedEndpoint.AUTHORIZE, """{"lsoNumber":"99999Z"}"""),
            listOf(FieldError("lsoNumber", "must match the LSO number on your profile")),
        )
        assertError(
            422,
            "PRECONDITION_FAILED",
            s.call(GatedEndpoint.AUTHORIZE, """{"lsoNumber":" "}"""),
            listOf(FieldError("lsoNumber", "is required")),
        )
        assertEquals(200, s.call(GatedEndpoint.AUTHORIZE, """{"lsoNumber":"12345A"}""").status)
    }

    @Test
    fun `stored-state and request preconditions are reported together`() {
        val s = Scenario(CONFLICT_REVIEW)
        s.setConflictStatus(ConflictStatus.PENDING)

        assertError(
            422,
            "PRECONDITION_FAILED",
            s.call(GatedEndpoint.AUTHORIZE, """{"lsoNumber":"99999Z"}"""),
            listOf(
                FieldError("conflictStatus", "the latest conflict check must have completed"),
                FieldError("lsoNumber", "must match the LSO number on your profile"),
            ),
        )
    }

    @Test
    fun `error messages never echo the submitted value`() {
        val s = Scenario(CONFLICT_REVIEW)

        val response = s.call(GatedEndpoint.AUTHORIZE, """{"lsoNumber":"SECRET-LSO-777"}""")

        assertEquals(422, response.status)
        assert("SECRET-LSO-777" !in response.body) { response.body }
    }

    // Handler, locking, and rollback

    @Test
    fun `when every check passes the handler's write and audit event are committed`() {
        val s = Scenario(CONFLICT_REVIEW)

        val response = s.call(GatedEndpoint.AUTHORIZE)

        assertEquals(200, response.status, response.body)
        assertEquals(AUTHORIZED, s.status())
        assertEquals(2, s.authorizations())
        assertEquals(listOf(AuditAction.SUBMISSION_AUTHORIZED), s.events().map { it.action })
    }

    @Test
    fun `two concurrent requests on one submission run one after the other`() {
        val s = Scenario(CONFLICT_REVIEW)
        val pool = Executors.newFixedThreadPool(2)

        val responses =
            try {
                pool
                    .invokeAll(List(2) { Callable { s.call(GatedEndpoint.AUTHORIZE, """{"holdMs":1000}""") } })
                    .map { it.get() }
            } finally {
                pool.shutdown()
            }

        // The second request waited for the first one's lock, then saw `authorized`: its handler never ran.
        assertEquals(listOf(200, 409), responses.map { it.status }.sorted(), responses.toString())
        assertError(409, "INVALID_STATE", responses.single { it.status == 409 })
        assertEquals(1, s.handlerRuns())
        assertEquals(AUTHORIZED, s.status())
        assertEquals(2, s.authorizations())
        assertEquals(listOf(AuditAction.SUBMISSION_AUTHORIZED), s.events().map { it.action })
    }

    @Test
    fun `if the handler fails after writing, nothing is committed`() {
        val s = Scenario(CONFLICT_REVIEW)

        val response = s.call(GatedEndpoint.AUTHORIZE, """{"fail":"handler"}""")

        assertError(500, "INTERNAL_SERVER_ERROR", response)
        assertEquals(1, s.handlerRuns())
        assertEquals(CONFLICT_REVIEW, s.status())
        assertEquals(1, s.authorizations())
        assertEquals(emptyList<Any>(), s.events())
    }

    @Test
    fun `if the audit write fails, nothing is committed`() {
        val s = Scenario(AUTHORIZED)

        val response = s.call(GatedEndpoint.DRAFT, """{"fail":"audit"}""")

        assertError(500, "INTERNAL_SERVER_ERROR", response)
        assertEquals(1, s.handlerRuns())
        assertEquals(1, s.authorizations())
        assertEquals(emptyList<Any>(), s.events())
    }
}
