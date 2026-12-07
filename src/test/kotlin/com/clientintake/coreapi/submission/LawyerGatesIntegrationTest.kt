package com.clientintake.coreapi.submission

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.db.jooq.enums.ConflictResolution
import com.clientintake.coreapi.db.jooq.enums.ConflictStatus
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.AUTHORIZED
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.CONFLICT_REVIEW
import com.clientintake.coreapi.db.jooq.tables.references.AUDIT_LOG
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_MATCH
import com.clientintake.coreapi.db.jooq.tables.references.LAWYER_AUTHORIZATION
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
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.LoggerFactory
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The two lawyer gates before drafting (PRI-28) over HTTP, with [FakeTokenVerifier] and a real database:
 * `POST /submissions/:id/conflicts/:matchId/resolve` and `POST /submissions/:id/authorize`. The guard's own checks
 * are covered by `GatedEndpointGuardIntegrationTest`; this covers each endpoint's rows of LLD §9.2, its body
 * preconditions, its writes, and its single audit event.
 */
@Tag("integration")
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LawyerGatesIntegrationTest : TestPropertyProvider {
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

    /** A firm with a signed-in lawyer (LSO number `12345A`) and one submission in [status] with [conflictStatus]. */
    private inner class Scenario(
        status: SubmissionStatus = CONFLICT_REVIEW,
        conflictStatus: ConflictStatus = ConflictStatus.CLEAR,
    ) {
        val firm = fixtures.firm()
        val uid = UUID.randomUUID().toString()
        val lawyer = fixtures.lawyer(firm, uid)
        val submission = fixtures.submission(firm, status)

        init {
            dsl
                .update(SUBMISSION)
                .set(SUBMISSION.CONFLICT_STATUS, conflictStatus)
                .where(SUBMISSION.ID.eq(submission))
                .execute()
        }

        /** A match on this submission with [resolution] (null: unresolved). */
        fun match(
            resolution: ConflictResolution? = null,
            superseded: Boolean = false,
        ): UUID {
            val record = fixtures.conflictRecord(firm, lawyer, fileNumber = UUID.randomUUID().toString())
            val match = fixtures.conflictMatch(submission, record)
            dsl
                .update(CONFLICT_MATCH)
                .set(CONFLICT_MATCH.RESOLUTION, resolution)
                .set(CONFLICT_MATCH.RESOLVED_BY, resolution?.let { lawyer })
                .set(CONFLICT_MATCH.RESOLVED_AT, resolution?.let { OffsetDateTime.now() })
                .set(CONFLICT_MATCH.SUPERSEDED_AT, if (superseded) OffsetDateTime.now() else null)
                .where(CONFLICT_MATCH.ID.eq(match))
                .execute()
            return match
        }

        fun resolve(
            matchId: UUID,
            resolution: String? = "no-conflict",
            token: String = "valid-$uid",
            id: UUID = submission,
        ): TestResponse {
            val body = resolution?.let { """{"resolution":"$it"}""" } ?: "{}"
            return client.send(HttpRequest.POST("/submissions/$id/conflicts/$matchId/resolve", body).bearerAuth(token))
        }

        fun authorize(
            body: String = """{"lawyerName":"Test Lawyer","lsoNumber":"12345A"}""",
            token: String = "valid-$uid",
            id: UUID = submission,
        ) = client.send(HttpRequest.POST("/submissions/$id/authorize", body).bearerAuth(token))

        fun staffToken(): String = "valid-" + UUID.randomUUID().toString().also { fixtures.staff(firm, it) }

        fun status() = row(SUBMISSION.STATUS)

        fun conflictStatus() = row(SUBMISSION.CONFLICT_STATUS)

        private fun <T> row(field: org.jooq.TableField<*, T>) =
            dsl
                .select(field)
                .from(SUBMISSION)
                .where(SUBMISSION.ID.eq(submission))
                .fetchSingle()
                .value1()

        fun matchRow(id: UUID) = dsl.fetchSingle(CONFLICT_MATCH, CONFLICT_MATCH.ID.eq(id))

        fun authorizations() = dsl.fetch(LAWYER_AUTHORIZATION, LAWYER_AUTHORIZATION.SUBMISSION_ID.eq(submission))

        /** Every audit event of this firm, whatever the entity. */
        fun eventCount() = dsl.fetchCount(AUDIT_LOG, AUDIT_LOG.FIRM_ID.eq(firm))
    }

    /** Asserts the status and the whole error: code and, when given, per-field errors. */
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

    // Resolve: success

    @Test
    fun `resolving the last unresolved match stores the resolution and sets conflict status resolved`() {
        val s = Scenario(conflictStatus = ConflictStatus.REVIEW_NEEDED)
        val match = s.match()

        val response = s.resolve(match, "consent")

        assertEquals(200, response.status, response.body)
        val body = json(response)
        assertEquals(match.toString(), body.get("matchId")!!.stringValue)
        assertEquals("consent", body.get("resolution")!!.stringValue)
        assertEquals(s.lawyer.toString(), body.get("resolvedBy")!!.stringValue)
        assertEquals("resolved", body.get("conflictStatus")!!.stringValue)
        val row = s.matchRow(match)
        assertEquals(ConflictResolution.CONSENT, row.resolution)
        assertEquals(s.lawyer, row.resolvedBy)
        assertNotNull(row.resolvedAt)
        assertEquals(ConflictStatus.RESOLVED, s.conflictStatus())
        assertEquals(CONFLICT_REVIEW, s.status())
    }

    @Test
    fun `resolve writes exactly one conflict_resolved event on the match`() {
        val s = Scenario(conflictStatus = ConflictStatus.REVIEW_NEEDED)
        val match = s.match()

        s.resolve(match, "no-conflict")

        assertEquals(1, s.eventCount())
        val event = auditLog.eventsFor(dsl, s.firm, AuditEntity.CONFLICT_MATCH, match).single()
        assertEquals(AuditAction.CONFLICT_RESOLVED, event.action)
        assertEquals(s.lawyer, event.actorId)
        val metadata = jsonMapper.readValue(event.metadata.data(), JsonNode::class.java)!!
        assertEquals(s.submission.toString(), metadata.get("submissionId")!!.stringValue)
        assertEquals("no-conflict", metadata.get("resolution")!!.stringValue)
    }

    @Test
    fun `conflict status stays review_needed while another current match is unresolved`() {
        val s = Scenario(conflictStatus = ConflictStatus.REVIEW_NEEDED)
        val first = s.match()
        s.match()

        val response = s.resolve(first)

        assertEquals("review_needed", json(response).get("conflictStatus")!!.stringValue)
        assertEquals(ConflictStatus.REVIEW_NEEDED, s.conflictStatus())
    }

    @Test
    fun `an unresolved superseded match doesn't keep conflict status at review_needed`() {
        val s = Scenario(conflictStatus = ConflictStatus.REVIEW_NEEDED)
        s.match(superseded = true)
        val current = s.match()

        s.resolve(current)

        assertEquals(ConflictStatus.RESOLVED, s.conflictStatus())
    }

    @Test
    fun `resolving while a re-check is pending leaves conflict status pending`() {
        val s = Scenario(conflictStatus = ConflictStatus.PENDING)
        val match = s.match()

        val response = s.resolve(match)

        assertEquals(200, response.status, response.body)
        assertEquals("pending", json(response).get("conflictStatus")!!.stringValue)
        assertEquals(ConflictStatus.PENDING, s.conflictStatus())
    }

    @Test
    fun `a resolution can be changed before authorization, each change writing one event`() {
        val s = Scenario(conflictStatus = ConflictStatus.REVIEW_NEEDED)
        val match = s.match()
        s.resolve(match, "consent")

        val response = s.resolve(match, "no-conflict")

        assertEquals(200, response.status, response.body)
        assertEquals(ConflictResolution.NO_CONFLICT, s.matchRow(match).resolution)
        assertEquals(2, s.eventCount())
    }

    // Resolve: failures write nothing

    @ParameterizedTest
    @EnumSource(SubmissionStatus::class, names = ["CONFLICT_REVIEW"], mode = EnumSource.Mode.EXCLUDE)
    fun `resolve outside conflict_review is 409 INVALID_STATE`(status: SubmissionStatus) {
        val s = Scenario(status, ConflictStatus.REVIEW_NEEDED)
        val match = s.match()

        assertError(409, "INVALID_STATE", s.resolve(match))
        assertEquals(null, s.matchRow(match).resolution)
        assertEquals(0, s.eventCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "conflict", "NO_CONFLICT", "Jane Doe consented"])
    fun `resolve with a value that isn't a resolution is 422 and doesn't echo it`(value: String) {
        val s = Scenario(conflictStatus = ConflictStatus.REVIEW_NEEDED)
        val match = s.match()

        val response = s.resolve(match, value)

        assertError(
            422,
            "PRECONDITION_FAILED",
            response,
            listOf(FieldError("resolution", "must be one of no-conflict, consent, decline")),
        )
        assertFalse(response.body.contains("Jane"), response.body)
        assertEquals(null, s.matchRow(match).resolution)
        assertEquals(0, s.eventCount())
    }

    @Test
    fun `resolve without a resolution is 422`() {
        val s = Scenario(conflictStatus = ConflictStatus.REVIEW_NEEDED)

        assertError(422, "PRECONDITION_FAILED", s.resolve(s.match(), resolution = null))
        assertEquals(0, s.eventCount())
    }

    @Test
    fun `resolve on a match from another submission is 404`() {
        val s = Scenario(conflictStatus = ConflictStatus.REVIEW_NEEDED)
        s.match()
        val otherSubmission = Scenario(conflictStatus = ConflictStatus.REVIEW_NEEDED)
        val theirs = otherSubmission.match()
        val sameFirmOther = fixtures.submission(s.firm, CONFLICT_REVIEW)
        val sameFirmMatch = fixtures.conflictMatch(sameFirmOther, fixtures.conflictRecord(s.firm, s.lawyer, fileNumber = "X"))

        assertError(404, "NOT_FOUND", s.resolve(sameFirmMatch))
        assertError(404, "NOT_FOUND", s.resolve(theirs))
        assertError(404, "NOT_FOUND", s.resolve(UUID.randomUUID()))
        assertEquals(null, s.matchRow(sameFirmMatch).resolution)
        assertEquals(0, s.eventCount())
    }

    @Test
    fun `resolve on another firm's submission is 403`() {
        val mine = Scenario()
        val theirs = Scenario(conflictStatus = ConflictStatus.REVIEW_NEEDED)
        val match = theirs.match()

        assertError(403, "FORBIDDEN", mine.resolve(match, id = theirs.submission))
        assertEquals(0, theirs.eventCount())
    }

    @Test
    fun `resolve on a superseded match is 409 INVALID_STATE`() {
        val s = Scenario(conflictStatus = ConflictStatus.CLEAR)
        val match = s.match(superseded = true)

        assertError(409, "INVALID_STATE", s.resolve(match))
        assertEquals(null, s.matchRow(match).resolution)
        assertEquals(0, s.eventCount())
    }

    @Test
    fun `staff get 403 on resolve`() {
        val s = Scenario(conflictStatus = ConflictStatus.REVIEW_NEEDED)
        val match = s.match()

        assertError(403, "FORBIDDEN", s.resolve(match, token = s.staffToken()))
        assertEquals(null, s.matchRow(match).resolution)
        assertEquals(0, s.eventCount())
    }

    @Test
    fun `after a decline, resolving any other match is 409 MATTER_DECLINED`() {
        val s = Scenario(conflictStatus = ConflictStatus.REVIEW_NEEDED)
        val first = s.match()
        val second = s.match()
        assertEquals(200, s.resolve(first, "decline").status)

        assertError(409, "MATTER_DECLINED", s.resolve(second))
        assertError(409, "MATTER_DECLINED", s.resolve(first, "consent"))
        assertEquals(1, s.eventCount())
    }

    // Authorize: success

    @Test
    fun `authorize records the authorization, moves to authorized, and writes one submission_authorized event`() {
        val s = Scenario(conflictStatus = ConflictStatus.RESOLVED)
        s.match(ConflictResolution.CONSENT)

        val response = s.authorize()

        assertEquals(200, response.status, response.body)
        val authorization = s.authorizations().single()
        assertEquals(s.lawyer, authorization.lawyerId)
        assertEquals("12345A", authorization.lsoNumber)
        assertEquals(AUTHORIZED, s.status())
        val body = json(response)
        assertEquals(s.submission.toString(), body.get("id")!!.stringValue)
        assertEquals("authorized", body.get("status")!!.stringValue)
        val summary = body.get("authorization")!!
        assertEquals(authorization.id.toString(), summary.get("id")!!.stringValue)
        assertEquals(s.lawyer.toString(), summary.get("lawyerId")!!.stringValue)
        assertEquals("Test Lawyer", summary.get("lawyerName")!!.stringValue)
        assertEquals("12345A", summary.get("lsoNumber")!!.stringValue)

        assertEquals(1, s.eventCount())
        val event = auditLog.eventsFor(dsl, s.firm, AuditEntity.SUBMISSION, s.submission).single()
        assertEquals(AuditAction.SUBMISSION_AUTHORIZED, event.action)
        assertEquals(s.lawyer, event.actorId)
        val metadata = jsonMapper.readValue(event.metadata.data(), JsonNode::class.java)!!
        assertEquals(authorization.id.toString(), metadata.get("authorizationId")!!.stringValue)
        assertEquals("conflict_review", metadata.get("fromStatus")!!.stringValue)
        assertEquals("authorized", metadata.get("toStatus")!!.stringValue)
    }

    @Test
    fun `authorize with no matches at all (conflict status clear) succeeds`() {
        val s = Scenario(conflictStatus = ConflictStatus.CLEAR)

        assertEquals(200, s.authorize().status)
        assertEquals(AUTHORIZED, s.status())
    }

    @Test
    fun `the LSO number sent is trimmed before it is compared`() {
        val s = Scenario()

        assertEquals(200, s.authorize("""{"lawyerName":"Test Lawyer","lsoNumber":" 12345A "}""").status)
    }

    @Test
    fun `resolving every match over HTTP then authorizing succeeds`() {
        val s = Scenario(conflictStatus = ConflictStatus.REVIEW_NEEDED)
        val first = s.match()
        val second = s.match()
        assertError(422, "PRECONDITION_FAILED", s.authorize())

        s.resolve(first, "no-conflict")
        s.resolve(second, "consent")

        assertEquals(200, s.authorize().status)
        assertEquals(AUTHORIZED, s.status())
        assertEquals(3, s.eventCount())
    }

    // Authorize: failures write nothing

    @ParameterizedTest
    @EnumSource(SubmissionStatus::class, names = ["CONFLICT_REVIEW"], mode = EnumSource.Mode.EXCLUDE)
    fun `authorize outside conflict_review is 409 INVALID_STATE`(status: SubmissionStatus) {
        val s = Scenario(status)

        assertError(409, "INVALID_STATE", s.authorize())
        assertEquals(status, s.status())
        assertEquals(0, s.authorizations().size)
        assertEquals(0, s.eventCount())
    }

    @ParameterizedTest
    @EnumSource(ConflictStatus::class, names = ["PENDING", "FAILED"])
    fun `authorize while the conflict check is pending or failed is 422`(conflictStatus: ConflictStatus) {
        val s = Scenario(conflictStatus = conflictStatus)

        assertError(
            422,
            "PRECONDITION_FAILED",
            s.authorize(),
            listOf(FieldError("conflictStatus", "the latest conflict check must have completed")),
        )
        assertEquals(0, s.authorizations().size)
        assertEquals(0, s.eventCount())
    }

    @Test
    fun `authorize while a match is unresolved is 422`() {
        val s = Scenario(conflictStatus = ConflictStatus.REVIEW_NEEDED)
        s.match(ConflictResolution.CONSENT)
        s.match()

        assertError(
            422,
            "PRECONDITION_FAILED",
            s.authorize(),
            listOf(FieldError("conflictMatches", "every conflict match must be resolved")),
        )
        assertEquals(CONFLICT_REVIEW, s.status())
        assertEquals(0, s.eventCount())
    }

    @Test
    fun `authorize without a name or LSO number is 422 for each`() {
        val s = Scenario()

        assertError(
            422,
            "PRECONDITION_FAILED",
            s.authorize("{}"),
            listOf(FieldError("lawyerName", "is required"), FieldError("lsoNumber", "is required")),
        )
        assertError(
            422,
            "PRECONDITION_FAILED",
            s.authorize("""{"lawyerName":"  ","lsoNumber":"12345A"}"""),
            listOf(FieldError("lawyerName", "is required")),
        )
        assertEquals(0, s.authorizations().size)
        assertEquals(0, s.eventCount())
    }

    @Test
    fun `authorize with an LSO number that doesn't match the profile is 422 and doesn't echo it`() {
        val s = Scenario()

        val response = s.authorize("""{"lawyerName":"Test Lawyer","lsoNumber":"SECRET-99999Z"}""")

        assertError(422, "PRECONDITION_FAILED", response, listOf(FieldError("lsoNumber", "must match the LSO number on your profile")))
        assertFalse(response.body.contains("SECRET"), response.body)
        assertEquals(0, s.authorizations().size)
        assertEquals(0, s.eventCount())
    }

    @Test
    fun `staff get 403 on authorize`() {
        val s = Scenario()

        assertError(403, "FORBIDDEN", s.authorize(token = s.staffToken()))
        assertEquals(CONFLICT_REVIEW, s.status())
        assertEquals(0, s.eventCount())
    }

    @Test
    fun `authorize on another firm's submission is 403`() {
        val mine = Scenario()
        val theirs = Scenario()

        assertError(403, "FORBIDDEN", mine.authorize(id = theirs.submission))
        assertEquals(CONFLICT_REVIEW, theirs.status())
        assertEquals(0, theirs.eventCount())
    }

    @Test
    fun `after a decline, authorize is 409 MATTER_DECLINED`() {
        val s = Scenario(conflictStatus = ConflictStatus.REVIEW_NEEDED)
        val match = s.match()
        s.resolve(match, "decline")
        assertEquals(ConflictStatus.RESOLVED, s.conflictStatus())

        assertError(409, "MATTER_DECLINED", s.authorize())
        assertEquals(CONFLICT_REVIEW, s.status())
        assertEquals(0, s.authorizations().size)
        assertEquals(1, s.eventCount())
    }

    @Test
    fun `the lawyer gates log no client data`() {
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        root.addAppender(appender)
        try {
            val s = Scenario(conflictStatus = ConflictStatus.REVIEW_NEEDED)
            val match = s.match()
            s.resolve(match, "Jane Doe consented")
            s.resolve(match, "consent")
            s.authorize("""{"lawyerName":"Jane Lawyer","lsoNumber":"SECRET-1"}""")
            s.authorize()
        } finally {
            root.detachAppender(appender)
        }

        val text = appender.list.joinToString("\n") { "${it.formattedMessage} ${it.keyValuePairs.orEmpty()}" }
        listOf("Test Client", "client@example.test", "Jane", "SECRET").forEach { assertFalse(text.contains(it), text) }
    }
}
