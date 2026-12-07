package com.clientintake.coreapi.submission

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.db.migrate
import com.clientintake.coreapi.support.Fixtures
import com.clientintake.coreapi.support.TestResponse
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
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.LoggerFactory
import java.util.UUID

/** POST /submissions/:id/assign, /accept, /decline over HTTP, with [FakeTokenVerifier] and a real database. */
@Tag("integration")
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TriageIntegrationTest : TestPropertyProvider {
    private val postgres = postgresContainer()

    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    @Inject
    lateinit var dsl: DSLContext

    @Inject
    lateinit var auditLog: AuditLog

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

    /** A firm with a signed-in staff user and one submission in [status]. */
    private inner class Scenario(
        status: SubmissionStatus = SubmissionStatus.NEW,
    ) {
        val firm = fixtures.firm()
        val uid = UUID.randomUUID().toString()
        val user = fixtures.staff(firm, uid)
        val submission = fixtures.submission(firm, status)

        fun post(
            action: String,
            body: String = "{}",
            id: UUID = submission,
        ) = client.send(HttpRequest.POST("/submissions/$id/$action", body).bearerAuth("valid-$uid"))

        fun status() =
            dsl
                .select(SUBMISSION.STATUS)
                .from(SUBMISSION)
                .where(SUBMISSION.ID.eq(submission))
                .fetchSingle()
                .value1()

        fun events() = auditLog.eventsFor(dsl, firm, AuditEntity.SUBMISSION, submission)
    }

    private fun assertError(
        status: Int,
        code: String,
        response: TestResponse,
    ) {
        assertEquals(status, response.status, response.body)
        assertEquals(code, Regex(""""code":"([A-Z_]+)"""").find(response.body)?.groupValues?.get(1), response.body)
    }

    // Happy paths

    @Test
    fun `assign moves a new submission to triage and returns its new state`() {
        val s = Scenario()
        val assignee = fixtures.lawyer(s.firm)

        val response = s.post("assign", """{"userId":"$assignee"}""")

        assertEquals(200, response.status, response.body)
        assertEquals(
            """{"id":"${s.submission}","status":"triage","assignedTo":"$assignee"}""",
            response.body,
        )
        assertEquals(listOf(AuditAction.SUBMISSION_ASSIGNED), s.events().map { it.action })
        assertEquals(s.user, s.events().single().actorId)
    }

    @Test
    fun `re-assigning in triage changes the assignee and writes another event`() {
        val s = Scenario()
        val first = fixtures.staff(s.firm)
        val second = fixtures.lawyer(s.firm)
        s.post("assign", """{"userId":"$first"}""")

        val response = s.post("assign", """{"userId":"$second"}""")

        assertEquals(200, response.status, response.body)
        assertEquals(
            """{"id":"${s.submission}","status":"triage","assignedTo":"$second"}""",
            response.body,
        )
        assertEquals(2, s.events().size)
    }

    @Test
    fun `accept moves a submission in triage to conflict review`() {
        val s = Scenario(SubmissionStatus.TRIAGE)

        val response = s.post("accept")

        assertEquals(200, response.status, response.body)
        assertEquals(SubmissionStatus.CONFLICT_REVIEW, s.status())
        assertEquals(listOf(AuditAction.SUBMISSION_ACCEPTED), s.events().map { it.action })
    }

    @ParameterizedTest
    @ValueSource(strings = ["new", "triage", "conflict_review"])
    fun `decline stores the reason code from new, triage, or conflict review`(from: String) {
        val s = Scenario(SubmissionStatus.entries.single { it.literal == from })

        val response = s.post("decline", """{"reasonCode":"outside_practice_area"}""")

        assertEquals(200, response.status, response.body)
        assertEquals(
            """{"id":"${s.submission}","status":"declined","declineReason":"outside_practice_area"}""",
            response.body,
        )
        assertEquals(listOf(AuditAction.SUBMISSION_DECLINED), s.events().map { it.action })
    }

    // 401

    @ParameterizedTest
    @ValueSource(strings = ["assign", "accept", "decline"])
    fun `triage actions without a valid token return 401 and change nothing`(action: String) {
        val s = Scenario(SubmissionStatus.TRIAGE)
        val body = """{"userId":"${s.user}","reasonCode":"other"}"""

        assertError(401, "UNAUTHENTICATED", client.send(HttpRequest.POST("/submissions/${s.submission}/$action", body)))
        assertError(
            401,
            "UNAUTHENTICATED",
            client.send(HttpRequest.POST("/submissions/${s.submission}/$action", body).bearerAuth("expired")),
        )
        assertEquals(SubmissionStatus.TRIAGE, s.status())
        assertEquals(emptyList<Any>(), s.events())
    }

    // 403 and 404

    @ParameterizedTest
    @ValueSource(strings = ["assign", "accept", "decline"])
    fun `triage actions on another firm's submission return 403 and change nothing`(action: String) {
        val mine = Scenario()
        val theirs = Scenario(SubmissionStatus.TRIAGE)

        val response = mine.post(action, """{"userId":"${mine.user}","reasonCode":"other"}""", id = theirs.submission)

        assertError(403, "FORBIDDEN", response)
        assertEquals(SubmissionStatus.TRIAGE, theirs.status())
        assertEquals(emptyList<Any>(), theirs.events())
    }

    @Test
    fun `a triage action on a missing submission returns 404`() {
        assertError(404, "NOT_FOUND", Scenario().post("accept", id = UUID.randomUUID()))
    }

    // 409

    @Test
    fun `accept outside triage returns 409 INVALID_STATE`() {
        val s = Scenario(SubmissionStatus.NEW)

        assertError(409, "INVALID_STATE", s.post("accept"))
        assertEquals(SubmissionStatus.NEW, s.status())
        assertEquals(emptyList<Any>(), s.events())
    }

    @Test
    fun `assign after triage returns 409 INVALID_STATE`() {
        val s = Scenario(SubmissionStatus.CONFLICT_REVIEW)

        assertError(409, "INVALID_STATE", s.post("assign", """{"userId":"${s.user}"}"""))
        assertEquals(emptyList<Any>(), s.events())
    }

    @ParameterizedTest
    @ValueSource(strings = ["authorized", "drafted", "certified", "declined"])
    fun `decline after conflict review returns 409 INVALID_STATE`(from: String) {
        val s = Scenario(SubmissionStatus.entries.single { it.literal == from })

        assertError(409, "INVALID_STATE", s.post("decline", """{"reasonCode":"other"}"""))
        assertEquals(emptyList<Any>(), s.events())
    }

    // 422

    @Test
    fun `assign to a user of another firm returns 422 and changes nothing`() {
        val s = Scenario()
        val outsider = fixtures.staff(fixtures.firm())

        val response = s.post("assign", """{"userId":"$outsider"}""")

        assertError(422, "VALIDATION_FAILED", response)
        assertEquals(
            """{"error":{"code":"VALIDATION_FAILED","message":"Request validation failed",""" +
                """"fields":[{"field":"userId","message":"must be an active user in your firm"}]}}""",
            response.body,
        )
        assertEquals(SubmissionStatus.NEW, s.status())
        assertEquals(emptyList<Any>(), s.events())
    }

    @Test
    fun `assign without a user ID returns 422`() {
        assertError(422, "VALIDATION_FAILED", Scenario().post("assign", "{}"))
    }

    @Test
    fun `decline without a reason code or with an unknown one returns 422 without echoing the value`() {
        val s = Scenario(SubmissionStatus.TRIAGE)

        assertError(422, "VALIDATION_FAILED", s.post("decline", "{}"))
        val unknown = s.post("decline", """{"reasonCode":"Jane Client was rude"}""")
        assertError(422, "VALIDATION_FAILED", unknown)
        assertFalse(unknown.body.contains("Jane"), unknown.body)
        assertEquals(SubmissionStatus.TRIAGE, s.status())
        assertEquals(emptyList<Any>(), s.events())
    }

    @Test
    fun `triage actions log no client data`() {
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        root.addAppender(appender)
        try {
            val s = Scenario()
            s.post("assign", """{"userId":"${s.user}"}""")
            s.post("accept")
            s.post("decline", """{"reasonCode":"Jane Client was rude"}""")
            s.post("decline", """{"reasonCode":"other"}""")
        } finally {
            root.detachAppender(appender)
        }

        val text = appender.list.joinToString("\n") { "${it.formattedMessage} ${it.keyValuePairs.orEmpty()}" }
        listOf("Test Client", "client@example.test", "Jane").forEach { assertFalse(text.contains(it), text) }
    }
}
