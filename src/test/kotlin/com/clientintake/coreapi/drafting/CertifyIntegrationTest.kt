package com.clientintake.coreapi.drafting

import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.db.jooq.enums.ConflictResolution
import com.clientintake.coreapi.db.jooq.enums.ConflictStatus
import com.clientintake.coreapi.db.jooq.enums.DraftStatus
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.CERTIFIED
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.DRAFTED
import com.clientintake.coreapi.db.jooq.tables.references.AUDIT_LOG
import com.clientintake.coreapi.db.jooq.tables.references.CERTIFICATION
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_MATCH
import com.clientintake.coreapi.db.jooq.tables.references.DRAFT
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.db.migrate
import com.clientintake.coreapi.error.ErrorBody
import com.clientintake.coreapi.error.ErrorResponse
import com.clientintake.coreapi.error.FieldError
import com.clientintake.coreapi.support.Fixtures
import com.clientintake.coreapi.support.TestResponse
import com.clientintake.coreapi.support.connect
import com.clientintake.coreapi.support.postgresContainer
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
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * `POST /drafts/:id/certify` (PRI-30) over HTTP, with [FakeTokenVerifier] and a real database. The guard's own checks
 * are covered by `GatedEndpointGuardIntegrationTest`; this covers certify's rows of LLD §9.2, the latest-draft rule,
 * the body preconditions, and the single certification and audit event it writes.
 */
@Tag("integration")
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CertifyIntegrationTest : TestPropertyProvider {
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
     * A firm with a signed-in lawyer (LSO number `12345A`) and one authorized submission in [status] whose only draft
     * (version 1) is in [draftStatus].
     */
    private inner class Scenario(
        status: SubmissionStatus = DRAFTED,
        draftStatus: DraftStatus = DraftStatus.COMPLETED,
    ) {
        val firm = fixtures.firm()
        val uid = UUID.randomUUID().toString()
        val lawyer = fixtures.lawyer(firm, uid)
        val submission = fixtures.submission(firm, status)
        val draft = fixtures.draft(submission, version = 1, status = draftStatus)

        init {
            dsl
                .update(SUBMISSION)
                .set(SUBMISSION.CONFLICT_STATUS, ConflictStatus.RESOLVED)
                .where(SUBMISSION.ID.eq(submission))
                .execute()
            fixtures.authorization(submission, lawyer)
        }

        fun certify(
            body: String = VALID_BODY,
            token: String = "valid-$uid",
            id: UUID = draft,
        ) = client.send(HttpRequest.POST("/drafts/$id/certify", body).bearerAuth(token))

        fun staffToken(): String = "valid-" + UUID.randomUUID().toString().also { fixtures.staff(firm, it) }

        fun status() = dsl.fetchValue(SUBMISSION.STATUS, SUBMISSION.ID.eq(submission))

        fun certifications() =
            dsl
                .select(CERTIFICATION.asterisk())
                .from(CERTIFICATION)
                .join(DRAFT)
                .on(DRAFT.ID.eq(CERTIFICATION.DRAFT_ID))
                .where(DRAFT.SUBMISSION_ID.eq(submission))
                .fetchInto(CERTIFICATION)

        /** Every audit event of this firm, whatever the entity. */
        fun eventCount() = dsl.fetchCount(AUDIT_LOG, AUDIT_LOG.FIRM_ID.eq(firm))

        /** Asserts that nothing was written: no certification, no event, status unchanged. */
        fun assertNothingWritten(status: SubmissionStatus = DRAFTED) {
            assertEquals(0, certifications().size)
            assertEquals(0, eventCount())
            assertEquals(status, status())
        }
    }

    private fun assertError(
        status: Int,
        code: String,
        response: TestResponse,
        fields: List<FieldError>? = null,
    ) {
        assertEquals(status, response.status, response.body)
        val error = jsonMapper.readValue(response.body, ErrorResponse::class.java)!!.error
        assertEquals(code, error.code, response.body)
        if (fields != null) assertEquals(ErrorBody(code, error.message, fields), error, response.body)
    }

    private fun json(response: TestResponse) = jsonMapper.readValue(response.body, JsonNode::class.java)!!

    // Success

    @Test
    fun `certifying the latest completed draft records one certification and one event and moves to certified`() {
        val s = Scenario()

        val response = s.certify()

        assertEquals(200, response.status, response.body)
        val certification = s.certifications().single()
        assertEquals(s.draft, certification.draftId)
        assertEquals(s.lawyer, certification.lawyerId)
        assertEquals("12345A", certification.lsoNumber)
        assertEquals(true, certification.factsVerified)
        assertEquals(true, certification.lawConfirmed)
        assertEquals(CERTIFIED, s.status())

        val body = json(response)
        assertEquals(s.draft.toString(), body.get("draftId")!!.stringValue)
        assertEquals(1, body.get("version")!!.intValue)
        assertEquals(s.submission.toString(), body.get("submissionId")!!.stringValue)
        assertEquals("certified", body.get("status")!!.stringValue)
        val summary = body.get("certification")!!
        assertEquals(certification.id.toString(), summary.get("id")!!.stringValue)
        assertEquals(s.lawyer.toString(), summary.get("lawyerId")!!.stringValue)
        assertEquals("Test Lawyer", summary.get("lawyerName")!!.stringValue)
        assertEquals("12345A", summary.get("lsoNumber")!!.stringValue)
        assertNotNull(summary.get("certifiedAt"))

        assertEquals(1, s.eventCount())
        val event = auditLog.eventsFor(dsl, s.firm, AuditEntity.SUBMISSION, s.submission).single()
        assertEquals(AuditAction.DRAFT_CERTIFIED, event.action)
        assertEquals(s.lawyer, event.actorId)
        val metadata = jsonMapper.readValue(event.metadata.data(), JsonNode::class.java)!!
        assertEquals(certification.id.toString(), metadata.get("certificationId")!!.stringValue)
        assertEquals(s.draft.toString(), metadata.get("draftId")!!.stringValue)
        assertEquals(1, metadata.get("draftVersion")!!.intValue)
        assertEquals("drafted", metadata.get("fromStatus")!!.stringValue)
        assertEquals("certified", metadata.get("toStatus")!!.stringValue)
    }

    @Test
    fun `the LSO number is trimmed before it is compared`() {
        val s = Scenario()

        val response = s.certify("""{"factsVerified":true,"lawConfirmed":true,"lawyerName":"Test Lawyer","lsoNumber":" 12345A "}""")

        assertEquals(200, response.status, response.body)
    }

    @Test
    fun `a certified draft is read back without the DRAFT label`() {
        val s = Scenario()
        assertEquals(200, s.certify().status)

        val draft = json(client.send(HttpRequest.GET<Any>("/drafts/${s.draft}").bearerAuth("valid-${s.uid}")))

        assertNotNull(draft.get("certifiedAt"))
        assertFalse(draft.get("body")!!.stringValue.startsWith(DRAFT_LABEL))
    }

    @Test
    fun `once certified, a new draft request is 409 INVALID_STATE`() {
        val s = Scenario()
        assertEquals(200, s.certify().status)

        val response =
            client.send(
                HttpRequest.POST("/submissions/${s.submission}/draft", """{"simplified":false}""").bearerAuth("valid-${s.uid}"),
            )

        assertError(409, "INVALID_STATE", response)
        assertEquals(1, dsl.fetchCount(DRAFT, DRAFT.SUBMISSION_ID.eq(s.submission)))
    }

    @Test
    fun `certifying twice is 409 and keeps one certification`() {
        val s = Scenario()
        assertEquals(200, s.certify().status)

        assertError(409, "INVALID_STATE", s.certify())
        assertEquals(1, s.certifications().size)
        assertEquals(1, s.eventCount())
    }

    @Test
    fun `of two concurrent certifications of one draft, one succeeds and the other is 409`() {
        val s = Scenario()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val calls = List(2) { pool.submit(Callable { start.await().let { s.certify() } }) }
            start.countDown()
            val statuses = calls.map { it.get().status }.sorted()

            assertEquals(listOf(200, 409), statuses)
        } finally {
            pool.shutdown()
        }
        assertEquals(1, s.certifications().size)
        assertEquals(1, s.eventCount())
    }

    // LLD §9.2: allowed only in drafted

    @ParameterizedTest(name = "{0}")
    @EnumSource(SubmissionStatus::class, names = ["DRAFTED"], mode = EnumSource.Mode.EXCLUDE)
    fun `certify is 409 INVALID_STATE in every status but drafted`(status: SubmissionStatus) {
        val s = Scenario(status)

        assertError(409, "INVALID_STATE", s.certify())
        s.assertNothingWritten(status)
    }

    // Latest completed version only

    @Test
    fun `certifying an older completed version is 409 INVALID_STATE`() {
        val s = Scenario()
        fixtures.draft(s.submission, version = 2, status = DraftStatus.COMPLETED)

        assertError(409, "INVALID_STATE", s.certify())
        s.assertNothingWritten()
    }

    @ParameterizedTest(name = "newer version {0}")
    @EnumSource(DraftStatus::class, names = ["QUEUED", "RUNNING", "FAILED"])
    fun `a newer version that is queued, running, or failed blocks certifying the older one`(newer: DraftStatus) {
        val s = Scenario()
        fixtures.draft(s.submission, version = 2, status = newer)

        assertError(409, "INVALID_STATE", s.certify())
        s.assertNothingWritten()
    }

    @ParameterizedTest(name = "latest version {0}")
    @EnumSource(DraftStatus::class, names = ["QUEUED", "RUNNING", "FAILED"])
    fun `a latest version that is not completed cannot be certified`(draftStatus: DraftStatus) {
        val s = Scenario(draftStatus = draftStatus)

        assertError(409, "INVALID_STATE", s.certify())
        s.assertNothingWritten()
    }

    @Test
    fun `an older version is 409 even when the body also fails its preconditions`() {
        val s = Scenario()
        fixtures.draft(s.submission, version = 2, status = DraftStatus.COMPLETED)

        assertError(409, "INVALID_STATE", s.certify("{}"))
    }

    // Body preconditions (422)

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.clientintake.coreapi.drafting.CertifyIntegrationTest#invalidBodies")
    fun `a false or missing attestation, or a missing or mismatched name or LSO number, is 422`(
        case: String,
        body: String,
        expected: FieldError,
    ) {
        val s = Scenario()

        assertError(422, "PRECONDITION_FAILED", s.certify(body), listOf(expected))
        s.assertNothingWritten()
    }

    @Test
    fun `an empty body reports every precondition together`() {
        val s = Scenario()

        assertError(
            422,
            "PRECONDITION_FAILED",
            s.certify("{}"),
            listOf(
                FieldError("factsVerified", "must be confirmed"),
                FieldError("lawConfirmed", "must be confirmed"),
                FieldError("lawyerName", "is required"),
                FieldError("lsoNumber", "is required"),
            ),
        )
        s.assertNothingWritten()
    }

    // Roles, firms, decline

    @Test
    fun `a staff user is 403 and nothing is written`() {
        val s = Scenario()

        assertError(403, "FORBIDDEN", s.certify(token = s.staffToken()))
        s.assertNothingWritten()
    }

    @Test
    fun `another firm's draft is 403 and a missing one 404`() {
        val s = Scenario()
        val other = Scenario()

        assertError(403, "FORBIDDEN", other.certify(id = s.draft))
        assertError(404, "NOT_FOUND", s.certify(id = UUID.randomUUID()))
        s.assertNothingWritten()
    }

    @Test
    fun `a matter with a decline resolution is 409 MATTER_DECLINED`() {
        val s = Scenario()
        val record = fixtures.conflictRecord(s.firm, s.lawyer, fileNumber = UUID.randomUUID().toString())
        val match = fixtures.conflictMatch(s.submission, record)
        dsl
            .update(CONFLICT_MATCH)
            .set(CONFLICT_MATCH.RESOLUTION, ConflictResolution.DECLINE)
            .set(CONFLICT_MATCH.RESOLVED_BY, s.lawyer)
            .set(CONFLICT_MATCH.RESOLVED_AT, OffsetDateTime.now())
            .where(CONFLICT_MATCH.ID.eq(match))
            .execute()

        assertError(409, "MATTER_DECLINED", s.certify())
        s.assertNothingWritten()
    }

    companion object {
        private const val VALID_BODY = """{"factsVerified":true,"lawConfirmed":true,"lawyerName":"Test Lawyer","lsoNumber":"12345A"}"""

        /** One broken field per body, the rest valid: (case, body, the one expected field error). */
        @JvmStatic
        fun invalidBodies(): List<Arguments> {
            fun body(
                factsVerified: String? = "true",
                lawConfirmed: String? = "true",
                lawyerName: String? = "\"Test Lawyer\"",
                lsoNumber: String? = "\"12345A\"",
            ) = mapOf(
                "factsVerified" to factsVerified,
                "lawConfirmed" to lawConfirmed,
                "lawyerName" to lawyerName,
                "lsoNumber" to lsoNumber,
            ).filterValues { it != null }
                .entries
                .joinToString(",", "{", "}") { (key, value) -> "\"$key\":$value" }

            val unconfirmed = "must be confirmed"
            return listOf(
                Arguments.of("factsVerified false", body(factsVerified = "false"), FieldError("factsVerified", unconfirmed)),
                Arguments.of("factsVerified missing", body(factsVerified = null), FieldError("factsVerified", unconfirmed)),
                Arguments.of("factsVerified null", body(factsVerified = "null"), FieldError("factsVerified", unconfirmed)),
                Arguments.of("lawConfirmed false", body(lawConfirmed = "false"), FieldError("lawConfirmed", unconfirmed)),
                Arguments.of("lawConfirmed missing", body(lawConfirmed = null), FieldError("lawConfirmed", unconfirmed)),
                Arguments.of("lawyerName missing", body(lawyerName = null), FieldError("lawyerName", "is required")),
                Arguments.of("lawyerName blank", body(lawyerName = "\"  \""), FieldError("lawyerName", "is required")),
                Arguments.of("lsoNumber missing", body(lsoNumber = null), FieldError("lsoNumber", "is required")),
                Arguments.of(
                    "lsoNumber mismatched",
                    body(lsoNumber = "\"99999Z\""),
                    FieldError("lsoNumber", "must match the LSO number on your profile"),
                ),
            )
        }
    }
}
