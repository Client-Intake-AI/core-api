package com.clientintake.coreapi.workflow

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditAction.CONFLICT_RECORD_CREATED
import com.clientintake.coreapi.audit.AuditAction.CONFLICT_RESOLVED
import com.clientintake.coreapi.audit.AuditAction.DRAFT_CERTIFIED
import com.clientintake.coreapi.audit.AuditAction.DRAFT_COMPLETED
import com.clientintake.coreapi.audit.AuditAction.DRAFT_DOWNLOADED
import com.clientintake.coreapi.audit.AuditAction.DRAFT_REQUESTED
import com.clientintake.coreapi.audit.AuditAction.SUBMISSION_ACCEPTED
import com.clientintake.coreapi.audit.AuditAction.SUBMISSION_ASSIGNED
import com.clientintake.coreapi.audit.AuditAction.SUBMISSION_AUTHORIZED
import com.clientintake.coreapi.audit.AuditAction.SUBMISSION_REOPENED_FOR_CONFLICTS
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditEvent
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.db.P0_FIRM_ID
import com.clientintake.coreapi.db.seedP0Firm
import com.clientintake.coreapi.drafting.DOCX_CONTENT_TYPE
import com.clientintake.coreapi.drafting.DRAFT_LABEL
import com.clientintake.coreapi.drafting.DraftAnalysisFixtures
import com.clientintake.coreapi.drafting.DraftAnalysisFixtures.OUTPUT_MARKER
import com.clientintake.coreapi.intake.IntakePayloads
import com.clientintake.coreapi.jobs.JobHandler
import com.clientintake.coreapi.jobs.JobQueue
import com.clientintake.coreapi.jobs.JobWorker
import com.clientintake.coreapi.jobs.WorkerSettings
import com.clientintake.coreapi.support.FakeLlmServer
import com.clientintake.coreapi.support.Fixtures
import com.clientintake.coreapi.support.TestPostgres
import com.clientintake.coreapi.support.TestResponse
import com.clientintake.coreapi.support.TestStorage
import com.clientintake.coreapi.support.send
import com.clientintake.coreapi.support.withCaptcha
import io.micronaut.http.HttpMethod
import io.micronaut.http.HttpRequest
import io.micronaut.http.MediaType
import io.micronaut.http.client.annotation.Client
import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.slf4j.LoggerFactory
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.CreateBucketRequest
import java.net.URI
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import io.micronaut.http.client.HttpClient as ApiClient
import java.net.http.HttpClient as StorageClient
import java.net.http.HttpRequest as StorageRequest
import java.net.http.HttpResponse as StorageResponse

/**
 * The whole backend flow (LLD §11, PRI-32): public intake → conflict check → triage → resolve → authorize → draft →
 * certify → download. Only public HTTP endpoints and the worker drive it, against a real database, the storage
 * emulator, the fake scanner, and a mocked LLM. The database is written directly only to set up the firms and users.
 *
 * Every intake goes to the P0 firm, so the scenarios share its conflict list: each one names parties no other uses.
 */
@Tag("integration")
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EndToEndWorkflowIntegrationTest : TestPropertyProvider {
    private val database = TestPostgres.migratedDatabase()
    private val llm = FakeLlmServer()

    @Inject
    @field:Client("/")
    lateinit var client: ApiClient

    @Inject
    lateinit var dsl: DSLContext

    @Inject
    lateinit var jsonMapper: JsonMapper

    @Inject
    lateinit var auditLog: AuditLog

    @Inject
    lateinit var s3: S3Client

    @Inject
    lateinit var handlers: List<JobHandler>

    private val fixtures by lazy { Fixtures(dsl) }
    private val storage = StorageClient.newHttpClient()
    private lateinit var worker: JobWorker
    private val logs = ListAppender<ILoggingEvent>()
    private val rootLogger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger

    // P0 firm users, and a lawyer of another firm.
    private val lawyerUid = UUID.randomUUID().toString()
    private val staffUid = UUID.randomUUID().toString()
    private val outsiderUid = UUID.randomUUID().toString()
    private lateinit var staffId: UUID

    override fun getProperties(): Map<String, String> {
        database.connect().use { seedP0Firm(it, "Test Firm") }
        return database.properties() + TestStorage.properties(BUCKET) +
            mapOf(
                "llm.base-url" to "${llm.url}/v1",
                "llm.model" to "local/model",
                // No template is counsel-approved yet (see CLAUDE.md, "Matter templates and Form 14A").
                "drafting.require-approved-templates" to "false",
            )
    }

    @BeforeAll
    fun start() {
        s3.createBucket(CreateBucketRequest.builder().bucket(BUCKET).build())
        fixtures.lawyer(P0_FIRM_ID, lawyerUid)
        staffId = fixtures.staff(P0_FIRM_ID, staffUid)
        fixtures.lawyer(fixtures.firm(), outsiderUid)
        // Every job handler in the context (conflict check, scan, clean-up, drafting), with retries in milliseconds.
        val settings =
            WorkerSettings(
                concurrency = 2,
                pollInterval = Duration.ofMillis(20),
                lease = Duration.ofSeconds(10),
                shutdownTimeout = Duration.ofSeconds(5),
                retryBaseDelay = Duration.ofMillis(20),
                retryMaxDelay = Duration.ofMillis(100),
            )
        worker = JobWorker(dsl, JobQueue(), handlers, settings).also { it.start() }
    }

    @AfterAll
    fun stop() {
        worker.stop()
        llm.close()
    }

    @BeforeEach
    fun captureLogs() {
        logs.list.clear()
        logs.start()
        rootLogger.addAppender(logs)
    }

    /** Whatever the scenario, the captured logs hold no intake content, names, or draft text. */
    @AfterEach
    fun assertNoClientDataLogged() {
        rootLogger.detachAppender(logs)
        assertTrue(logs.list.isNotEmpty(), "the run's logs were captured")
        val text =
            logs.list.joinToString("\n") {
                "${it.formattedMessage} ${it.keyValuePairs.orEmpty()} ${it.mdcPropertyMap} ${it.throwableProxy?.message}"
            }
        val clientData =
            listOf(IntakePayloads.CLIENT_NAME, IntakePayloads.CLIENT_EMAIL, "555-0100", "Quixote", "Crestline", FILENAME) +
                listOf(OUTPUT_MARKER, "STATEMENT OF CLAIM", "Toronto") + partiesNamed
        clientData.forEach { assertFalse(text.contains(it, ignoreCase = true), "Client data or draft text in logs: $it") }
    }

    // Scenario 1

    @Test
    fun `happy path with clear conflicts - intake with an attachment through to the certified download`() {
        val attachment = upload()
        val m = submitIntake(opposing = partyName(), attachmentIds = listOf(attachment))
        m.awaitCheck()
        m.expect("new", "clear")
        assertFalse(m.detail().bool("recheckNeeded"))
        m.awaitScan(attachment)
        val url = ok(m.call("GET", "/submissions/${m.id}/attachments/$attachment/url"))
        assertTrue(FILE.contentEquals(fetch(json(url).text("url"))))
        m.expect("new", "clear")

        m.assign(staffId)
        m.expect("triage", "clear", SUBMISSION_ASSIGNED)
        m.accept()
        m.expect("conflict_review", "clear", SUBMISSION_ACCEPTED)
        m.authorize()
        m.expect("authorized", "clear", SUBMISSION_AUTHORIZED)

        // The worker picks the draft up at once, so its queued state isn't asserted: only where it ends up.
        val draft = m.requestDraft()
        m.awaitDraft(draft, "completed")
        m.expect("drafted", "clear", DRAFT_REQUESTED, DRAFT_COMPLETED)
        assertTrue(m.draftBody(draft).startsWith(DRAFT_LABEL))

        m.certify(draft)
        m.expect("certified", "clear", DRAFT_CERTIFIED)
        assertFalse(m.draftBody(draft).startsWith(DRAFT_LABEL))

        val file = client.toBlocking().exchange(HttpRequest.GET<Any>("/drafts/$draft/download").bearerAuth(staff), ByteArray::class.java)
        assertEquals(200, file.code())
        assertEquals(DOCX_CONTENT_TYPE, file.contentType.get().toString())
        m.expect("certified", "clear", DRAFT_DOWNLOADED)
    }

    // Scenario 2

    @Test
    fun `a match on the conflict list is resolved as consent, then the matter is authorized and drafted`() {
        val adverse = partyName()
        addConflictEntry(adverse)
        val m = submitIntake(opposing = adverse)
        m.awaitCheck()
        m.expect("new", "review_needed")
        val match = m.onlyMatch()
        assertEquals(adverse, match.text("enteredName"))
        assertEquals("exact", match.text("risk"))

        m.assign(staffId)
        m.expect("triage", "review_needed", SUBMISSION_ASSIGNED)
        m.accept()
        m.expect("conflict_review", "review_needed", SUBMISSION_ACCEPTED)
        assertErrorCode(422, "PRECONDITION_FAILED", m.authorizeResponse(), "authorize waits for every match to be resolved")
        m.expect("conflict_review", "review_needed")

        m.resolve(match.text("id"), "consent")
        m.expect("conflict_review", "resolved", CONFLICT_RESOLVED)
        m.authorize()
        m.expect("authorized", "resolved", SUBMISSION_AUTHORIZED)
        val draft = m.requestDraft()
        m.awaitDraft(draft, "completed")
        m.expect("drafted", "resolved", DRAFT_REQUESTED, DRAFT_COMPLETED)
    }

    // Scenario 3

    @Test
    fun `a match resolved as decline blocks authorize and draft`() {
        val adverse = partyName()
        addConflictEntry(adverse)
        val m = submitIntake(opposing = adverse)
        m.awaitCheck()
        m.expect("new", "review_needed")
        m.assign(staffId)
        m.expect("triage", "review_needed", SUBMISSION_ASSIGNED)
        m.accept()
        m.expect("conflict_review", "review_needed", SUBMISSION_ACCEPTED)

        m.resolve(m.onlyMatch().text("id"), "decline")
        m.expect("conflict_review", "resolved", CONFLICT_RESOLVED)

        assertErrorCode(409, "MATTER_DECLINED", m.authorizeResponse())
        m.expect("conflict_review", "resolved")
        // A declined matter can't be authorized, so it never reaches a status that allows drafting: the guard's status
        // check (409 INVALID_STATE) refuses the draft before its decline check (409 MATTER_DECLINED) is reached.
        assertErrorCode(409, "INVALID_STATE", m.call("POST", "/submissions/${m.id}/draft", DRAFT_BODY))
        m.expect("conflict_review", "resolved")
    }

    // Scenario 4

    @Test
    fun `a conflict list change after authorization flags a re-check, which sends the matter back to conflict review`() {
        val adverse = partyName()
        val m = submitIntake(opposing = adverse)
        m.awaitCheck()
        m.expect("new", "clear")
        m.assign(staffId)
        m.expect("triage", "clear", SUBMISSION_ASSIGNED)
        m.accept()
        m.expect("conflict_review", "clear", SUBMISSION_ACCEPTED)
        m.authorize()
        m.expect("authorized", "clear", SUBMISSION_AUTHORIZED)
        assertFalse(m.detail().bool("recheckNeeded"))

        val entry = addConflictEntry(adverse)
        assertEquals(
            listOf(CONFLICT_RECORD_CREATED),
            auditLog.eventsFor(dsl, P0_FIRM_ID, AuditEntity.CONFLICT_RECORD, entry).map { it.action },
        )
        assertTrue(m.detail().bool("recheckNeeded"))
        m.expect("authorized", "clear")

        val recheck = m.call("POST", "/submissions/${m.id}/conflicts/check", "")
        assertEquals(202, recheck.status, recheck.body)
        m.awaitCheck()
        m.expect("conflict_review", "review_needed", SUBMISSION_REOPENED_FOR_CONFLICTS)
        assertFalse(m.detail().bool("recheckNeeded"))
        assertEquals(entry.toString(), m.onlyMatch().get("record")!!.text("id"))
    }

    // Scenario 5

    @Test
    fun `when the model keeps failing the draft fails, the matter stays authorized, and a new request succeeds`() {
        val m = submitIntake(opposing = partyName())
        m.awaitCheck()
        m.expect("new", "clear")
        m.assign(staffId)
        m.expect("triage", "clear", SUBMISSION_ASSIGNED)
        m.accept()
        m.expect("conflict_review", "clear", SUBMISSION_ACCEPTED)
        m.authorize()
        m.expect("authorized", "clear", SUBMISSION_AUTHORIZED)
        val answers = m.detail().get("answers")
        repeat(MAX_ATTEMPTS) { llm.respond(503, """{"error":{"message":"overloaded"}}""") }

        val failed = m.requestDraft(succeeds = false)
        assertEquals("PROVIDER_ERROR", m.awaitDraft(failed, "failed").text("errorCode"))
        m.expect("authorized", "clear", DRAFT_REQUESTED)
        assertEquals(answers, m.detail().get("answers"), "a failed draft never alters submitted data")

        val retry = m.requestDraft()
        m.awaitDraft(retry, "completed")
        m.expect("drafted", "clear", DRAFT_REQUESTED, DRAFT_COMPLETED)
        assertEquals(listOf(2 to "completed", 1 to "failed"), m.drafts().map { it.get("version")!!.intValue to it.text("status") })
    }

    // Scenario 6

    @Test
    fun `a user of another firm gets 403 on every firm endpoint for the first firm's matter`() {
        val adverse = partyName()
        val entry = addConflictEntry(adverse)
        val attachment = upload()
        val m = submitIntake(opposing = adverse, attachmentIds = listOf(attachment))
        m.awaitCheck()
        m.awaitScan(attachment)
        m.expect("new", "review_needed")
        m.assign(staffId)
        m.expect("triage", "review_needed", SUBMISSION_ASSIGNED)
        m.accept()
        m.expect("conflict_review", "review_needed", SUBMISSION_ACCEPTED)
        val match = m.onlyMatch().text("id")
        m.resolve(match, "no-conflict")
        m.expect("conflict_review", "resolved", CONFLICT_RESOLVED)
        m.authorize()
        m.expect("authorized", "resolved", SUBMISSION_AUTHORIZED)
        val draft = m.requestDraft()
        m.awaitDraft(draft, "completed")
        m.expect("drafted", "resolved", DRAFT_REQUESTED, DRAFT_COMPLETED)
        m.certify(draft)
        m.expect("certified", "resolved", DRAFT_CERTIFIED)

        val outsider = "valid-$outsiderUid"
        val calls =
            listOf(
                "GET" to "/submissions/${m.id}",
                "POST" to "/submissions/${m.id}/assign",
                "POST" to "/submissions/${m.id}/accept",
                "POST" to "/submissions/${m.id}/decline",
                "POST" to "/submissions/${m.id}/conflicts/check",
                "POST" to "/submissions/${m.id}/conflicts/$match/resolve",
                "POST" to "/submissions/${m.id}/authorize",
                "POST" to "/submissions/${m.id}/draft",
                "GET" to "/submissions/${m.id}/drafts",
                "GET" to "/submissions/${m.id}/attachments/$attachment/url",
                "GET" to "/drafts/$draft",
                "POST" to "/drafts/$draft/certify",
                "GET" to "/drafts/$draft/download",
                "PATCH" to "/conflicts/$entry",
                "DELETE" to "/conflicts/$entry",
            )
        for ((method, path) in calls) {
            val body = if (method == "GET" || method == "DELETE") null else outsiderBody(path)
            assertErrorCode(403, "FORBIDDEN", m.call(method, path, body, outsider), "$method $path")
        }
        val submissions = json(ok(call("GET", "/submissions?limit=100", token = outsider))).get("items")!!.values()
        assertTrue(submissions.none { it.text("id") == m.id.toString() })
        val entries = json(ok(call("GET", "/conflicts?limit=100", token = outsider))).get("items")!!.values()
        assertTrue(entries.none { it.text("id") == entry.toString() })

        // Nothing changed: same status, conflict status, and audit trail; no re-check was queued.
        m.expect("certified", "resolved")
        assertEquals(
            listOf(CONFLICT_RECORD_CREATED),
            auditLog.eventsFor(dsl, P0_FIRM_ID, AuditEntity.CONFLICT_RECORD, entry).map { it.action },
        )
    }

    // The matter, seen through the API

    /** A submission made through the public intake, with the audit trail every step so far should have written. */
    private inner class Matter(
        val id: UUID,
    ) {
        private val expectedTrail = mutableListOf<AuditAction>()

        fun call(
            method: String,
            path: String,
            body: String? = null,
            token: String = lawyer,
        ) = this@EndToEndWorkflowIntegrationTest.call(method, path, body, token)

        fun detail(): JsonNode = json(call("GET", "/submissions/$id").also { assertEquals(200, it.status, it.body) })

        /** The one current (not superseded) conflict match. */
        fun onlyMatch(): JsonNode = detail().get("conflictMatches")!!.values().single { it.get("supersededAt") == null }

        /** Newest version first. */
        fun drafts(): List<JsonNode> = detail().get("drafts")!!.values().toList()

        /**
         * Asserts the status, the conflict status, and the whole audit trail: the events of earlier steps plus [newEvents],
         * in order. The trail covers the submission and its matches, drafts, and attachments.
         */
        fun expect(
            status: String,
            conflictStatus: String,
            vararg newEvents: AuditAction,
        ) {
            val detail = detail()
            assertEquals(status, detail.text("status"), "status")
            assertEquals(conflictStatus, detail.text("conflictStatus"), "conflict status")
            expectedTrail += newEvents
            assertEquals(expectedTrail, trail().map { it.action }, "audit trail")
        }

        fun trail(): List<AuditEvent> {
            val detail = detail()

            fun ids(field: String) = detail.get(field)!!.values().map { UUID.fromString(it.text("id")) }
            return (
                listOf(AuditEntity.SUBMISSION to id) +
                    ids("conflictMatches").map { AuditEntity.CONFLICT_MATCH to it } +
                    ids("drafts").map { AuditEntity.DRAFT to it } +
                    ids("attachments").map { AuditEntity.ATTACHMENT to it }
            ).flatMap { (entity, entityId) -> auditLog.eventsFor(dsl, P0_FIRM_ID, entity, entityId) }
                .sortedBy { it.createdAt }
        }

        fun awaitCheck() = await("conflict check") { detail().text("conflictStatus") != "pending" }

        fun awaitScan(attachment: UUID) =
            await("malware scan") {
                detail()
                    .get("attachments")!!
                    .values()
                    .single { it.text("id") == attachment.toString() }
                    .text("scanStatus") == "clean"
            }

        fun awaitDraft(
            draft: UUID,
            status: String,
        ): JsonNode {
            fun current() = drafts().single { it.text("id") == draft.toString() }
            await("draft $status") { current().text("status") == status }
            return current()
        }

        fun assign(userId: UUID) = ok(call("POST", "/submissions/$id/assign", """{"userId":"$userId"}""", staff))

        fun accept() = ok(call("POST", "/submissions/$id/accept", "", staff))

        fun resolve(
            matchId: String,
            resolution: String,
        ) = ok(call("POST", "/submissions/$id/conflicts/$matchId/resolve", """{"resolution":"$resolution"}"""))

        fun authorizeResponse() = call("POST", "/submissions/$id/authorize", """{"lawyerName":"Test Lawyer","lsoNumber":"12345A"}""")

        fun authorize() = ok(authorizeResponse())

        /** Requests a draft (queueing a completion for the mocked LLM unless told not to) and returns its ID. */
        fun requestDraft(succeeds: Boolean = true): UUID {
            if (succeeds) llm.complete(DraftAnalysisFixtures.toJson(DraftAnalysisFixtures.analysis()))
            val response = call("POST", "/submissions/$id/draft", DRAFT_BODY, staff)
            assertEquals(202, response.status, response.body)
            return UUID.fromString(json(response).text("draftId"))
        }

        fun draftBody(draft: UUID): String = json(ok(call("GET", "/drafts/$draft"))).text("body")

        fun certify(draft: UUID) =
            ok(
                call(
                    "POST",
                    "/drafts/$draft/certify",
                    """{"factsVerified":true,"lawConfirmed":true,"lawyerName":"Test Lawyer","lsoNumber":"12345A"}""",
                ),
            )
    }

    // Helpers

    private val lawyer get() = "valid-$lawyerUid"
    private val staff get() = "valid-$staffUid"

    /** Party names used by the current test, which must stay out of the logs. */
    private val partiesNamed = mutableListOf<String>()

    /** A party name no other scenario uses: two random words, so it shares no token with another scenario's names. */
    private fun partyName(): String {
        fun word() = (1..9).map { ('a'..'z').random() }.joinToString("").replaceFirstChar { it.uppercase() }
        return "${word()} ${word()}".also { partiesNamed += it }
    }

    private fun call(
        method: String,
        path: String,
        body: String? = null,
        token: String = lawyer,
    ): TestResponse {
        val request = HttpRequest.create<Any>(HttpMethod.parse(method), path).bearerAuth(token)
        return client.send(if (body == null) request else request.body(body).contentType(MediaType.APPLICATION_JSON_TYPE))
    }

    private fun ok(response: TestResponse): TestResponse = response.also { assertEquals(200, it.status, it.body) }

    private fun json(response: TestResponse): JsonNode = jsonMapper.readValue(response.body, JsonNode::class.java)!!

    private fun JsonNode.text(field: String): String = get(field)!!.stringValue

    private fun JsonNode.bool(field: String): Boolean = get(field)!!.booleanValue

    private fun assertErrorCode(
        status: Int,
        code: String,
        response: TestResponse,
        message: String = "",
    ) {
        assertEquals(status, response.status, "$message ${response.body}")
        assertEquals(code, json(response).get("error")!!.text("code"), message)
    }

    /** A body the outsider's request would otherwise be accepted with, so only the firm check can refuse it. */
    private fun outsiderBody(path: String): String =
        when {
            path.endsWith("/assign") -> """{"userId":"$staffId"}"""
            path.endsWith("/decline") -> """{"reasonCode":"other"}"""
            path.endsWith("/resolve") -> """{"resolution":"consent"}"""
            path.endsWith("/authorize") -> """{"lawyerName":"Test Lawyer","lsoNumber":"12345A"}"""
            path.endsWith("/draft") -> DRAFT_BODY
            path.endsWith("/certify") -> """{"factsVerified":true,"lawConfirmed":true,"lawyerName":"Test Lawyer","lsoNumber":"12345A"}"""
            path.startsWith("/conflicts/") -> """{"name":"Renamed Entry"}"""
            else -> ""
        }

    private fun addConflictEntry(name: String): UUID {
        val response = call("POST", "/conflicts", """{"name":"$name","relationship":"adverse_party"}""")
        assertEquals(201, response.status, response.body)
        return UUID.fromString(json(response).text("id"))
    }

    /** Gets a signed upload URL, uploads [FILE] to the storage emulator, and returns the attachment ID. */
    private fun upload(): UUID {
        val body = """{"filename":"$FILENAME","mimeType":"application/pdf","size":${FILE.size},"category":"police_report"}"""
        val response =
            client.send(HttpRequest.POST("/public/attachments", body).contentType(MediaType.APPLICATION_JSON_TYPE).withCaptcha())
        assertEquals(201, response.status, response.body)
        val ticket = json(response)
        val put =
            storage.send(
                StorageRequest
                    .newBuilder(URI(ticket.text("uploadUrl")))
                    .header("Content-Type", "application/pdf")
                    .PUT(StorageRequest.BodyPublishers.ofByteArray(FILE))
                    .build(),
                StorageResponse.BodyHandlers.ofString(),
            )
        assertEquals(200, put.statusCode(), put.body())
        return UUID.fromString(ticket.text("attachmentId"))
    }

    private fun fetch(url: String): ByteArray =
        storage.send(StorageRequest.newBuilder(URI(url)).GET().build(), StorageResponse.BodyHandlers.ofByteArray()).body()

    /** Submits the public intake form (motor vehicle) naming [opposing] as the opposing party. */
    private fun submitIntake(
        opposing: String,
        attachmentIds: List<UUID> = emptyList(),
    ): Matter {
        val answers = IntakePayloads.motorVehicleAnswers().apply { put("opposingParties", listOf(opposing)) }
        val body = IntakePayloads.request(answers = answers).apply { if (attachmentIds.isNotEmpty()) put("attachmentIds", attachmentIds) }
        val response =
            client.send(
                HttpRequest.POST("/public/intake", IntakePayloads.toJson(body)).contentType(MediaType.APPLICATION_JSON_TYPE).withCaptcha(),
            )
        assertEquals(201, response.status, response.body)
        return Matter(UUID.fromString(json(response).text("reference")))
    }

    private fun await(
        what: String,
        done: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!done()) {
            if (System.nanoTime() > deadline) throw AssertionError("$what: timed out")
            Thread.sleep(25)
        }
    }

    private companion object {
        const val BUCKET = "workflow-test"
        const val FILENAME = "Zebulon Testclient police report.pdf"
        val FILE = "%PDF-1.4 synthetic test file".toByteArray()
        const val DRAFT_BODY = """{"placeOfTrial":"Toronto","simplified":false}"""

        /** The queue's default attempts per job, after which the draft fails for good. */
        const val MAX_ATTEMPTS = 5
    }
}
