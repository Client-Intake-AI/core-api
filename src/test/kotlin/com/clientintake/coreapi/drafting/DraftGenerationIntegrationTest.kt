package com.clientintake.coreapi.drafting

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.db.jooq.enums.ConflictResolution
import com.clientintake.coreapi.db.jooq.enums.DraftStatus
import com.clientintake.coreapi.db.jooq.enums.JobStatus
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.AUTHORIZED
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.DRAFTED
import com.clientintake.coreapi.db.jooq.tables.records.DraftRecord
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_MATCH
import com.clientintake.coreapi.db.jooq.tables.references.DRAFT
import com.clientintake.coreapi.db.jooq.tables.references.JOB
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.db.migrate
import com.clientintake.coreapi.drafting.DraftAnalysisFixtures.OUTPUT_MARKER
import com.clientintake.coreapi.drafting.DraftAnalysisFixtures.analysis
import com.clientintake.coreapi.drafting.DraftAnalysisFixtures.toJson
import com.clientintake.coreapi.error.ErrorResponse
import com.clientintake.coreapi.error.FieldError
import com.clientintake.coreapi.intake.IntakePayloads
import com.clientintake.coreapi.jobs.Job
import com.clientintake.coreapi.jobs.JobFailedException
import com.clientintake.coreapi.jobs.JobQueue
import com.clientintake.coreapi.jobs.JobWorker
import com.clientintake.coreapi.jobs.WorkerSettings
import com.clientintake.coreapi.submission.SubmissionStateMachine
import com.clientintake.coreapi.support.FakeLlmServer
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
import org.jooq.JSONB
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Draft generation (PRI-29) over HTTP and through the job handler, with [FakeTokenVerifier], a real database, and a
 * mocked OpenAI-compatible server ([FakeLlmServer]). The guard's own checks are covered by
 * `GatedEndpointGuardIntegrationTest`; this covers `POST /draft`'s rows of LLD §9.2, its writes, the job, and the
 * read endpoints.
 */
@Tag("integration")
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DraftGenerationIntegrationTest : TestPropertyProvider {
    private val postgres = postgresContainer()
    private val llm = FakeLlmServer()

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
    lateinit var drafting: DraftGeneration

    @Inject
    lateinit var generator: DraftAnalysisGenerator

    @Inject
    lateinit var stateMachine: SubmissionStateMachine

    private val fixtures by lazy { Fixtures(dsl) }
    private val workers = mutableListOf<JobWorker>()

    override fun getProperties(): Map<String, String> {
        postgres.start()
        postgres.connect().use { migrate(it) }
        return mapOf(
            "datasources.default.url" to postgres.jdbcUrl,
            "datasources.default.username" to postgres.username,
            "datasources.default.password" to postgres.password,
            "llm.base-url" to "${llm.url}/v1",
            "llm.model" to "local/model",
            "micronaut.http.services.llm.read-timeout" to "1s",
            // No template is counsel-approved yet (see CLAUDE.md, "Matter templates and Form 14A").
            "drafting.require-approved-templates" to "false",
        )
    }

    @AfterEach
    fun stopWorkers() {
        workers.forEach { it.stop() }
        workers.clear()
    }

    @AfterAll
    fun stop() {
        llm.close()
        postgres.stop()
    }

    /** A firm with a signed-in lawyer and one motor-vehicle submission in [status], authorized unless told not to. */
    private inner class Scenario(
        status: SubmissionStatus = AUTHORIZED,
        authorized: Boolean = true,
    ) {
        val firm = fixtures.firm()
        val uid = UUID.randomUUID().toString()
        val lawyer = fixtures.lawyer(firm, uid)
        val submission =
            fixtures.submission(firm, status).also {
                dsl
                    .update(SUBMISSION)
                    .set(SUBMISSION.CLIENT_NAME, IntakePayloads.CLIENT_NAME)
                    .set(SUBMISSION.ANSWERS, JSONB.valueOf(IntakePayloads.toJson(IntakePayloads.motorVehicleAnswers())))
                    .where(SUBMISSION.ID.eq(it))
                    .execute()
                if (authorized) fixtures.authorization(it, lawyer)
            }
        val token = "valid-$uid"

        fun request(
            body: String = """{"placeOfTrial":"Toronto","simplified":false}""",
            token: String = this.token,
            id: UUID = submission,
        ) = client.send(HttpRequest.POST("/submissions/$id/draft", body).bearerAuth(token))

        /** Requests a draft and returns its ID. */
        fun requestDraft(): UUID {
            val response = request()
            assertEquals(202, response.status, response.body)
            return UUID.fromString(json(response).get("draftId")!!.stringValue)
        }

        fun getDraft(
            id: UUID,
            token: String = this.token,
        ) = client.send(HttpRequest.GET<Any>("/drafts/$id").bearerAuth(token))

        fun listDrafts(
            query: String = "",
            token: String = this.token,
        ) = client.send(HttpRequest.GET<Any>("/submissions/$submission/drafts$query").bearerAuth(token))

        fun status(): SubmissionStatus =
            dsl
                .select(SUBMISSION.STATUS)
                .from(SUBMISSION)
                .where(SUBMISSION.ID.eq(submission))
                .fetchSingle(SUBMISSION.STATUS)!!

        fun setStatus(status: SubmissionStatus) {
            dsl
                .update(SUBMISSION)
                .set(SUBMISSION.STATUS, status)
                .where(SUBMISSION.ID.eq(submission))
                .execute()
        }

        fun otherFirmToken(): String = "valid-" + UUID.randomUUID().toString().also { fixtures.lawyer(fixtures.firm(), it) }

        fun events(action: AuditAction) =
            auditLog.eventsFor(dsl, firm, AuditEntity.SUBMISSION, submission).filter { it.action == action } +
                dsl
                    .select(DRAFT.ID)
                    .from(DRAFT)
                    .where(DRAFT.SUBMISSION_ID.eq(submission))
                    .fetch(DRAFT.ID)
                    .flatMap { auditLog.eventsFor(dsl, firm, AuditEntity.DRAFT, it!!) }
                    .filter { it.action == action }
    }

    private fun draft(id: UUID): DraftRecord = dsl.fetchSingle(DRAFT, DRAFT.ID.eq(id))

    private fun jobFor(draftId: UUID) = dsl.fetchSingle(JOB, JOB.TYPE.eq(DRAFT_GENERATION_JOB).and(JOB.ENTITY_ID.eq(draftId)))

    /** Runs the draft's job once, as the worker would (attempt 1). */
    private fun runJob(
        draftId: UUID,
        handler: DraftGeneration = drafting,
    ) = handler.handle(Job(jobFor(draftId).id!!, DRAFT_GENERATION_JOB, draftId, 1))

    private fun json(response: TestResponse) = jsonMapper.readValue(response.body, JsonNode::class.java)!!

    private fun assertError(
        status: Int,
        code: String,
        response: TestResponse,
    ): List<FieldError>? {
        assertEquals(status, response.status, response.body)
        val error = jsonMapper.readValue(response.body, ErrorResponse::class.java)!!.error
        assertEquals(code, error.code, response.body)
        return error.fields
    }

    // POST /submissions/:id/draft: LLD §9.2 and §9.1

    @ParameterizedTest
    @EnumSource(SubmissionStatus::class, names = ["AUTHORIZED", "DRAFTED"])
    fun `requesting a draft is accepted with 202 in authorized and drafted`(status: SubmissionStatus) {
        val s = Scenario(status)

        val response = s.request()

        assertEquals(202, response.status, response.body)
        assertEquals(1, json(response).get("version")!!.intValue)
    }

    @ParameterizedTest
    @EnumSource(SubmissionStatus::class, names = ["AUTHORIZED", "DRAFTED"], mode = EnumSource.Mode.EXCLUDE)
    fun `requesting a draft in any other status is 409 INVALID_STATE and creates nothing`(status: SubmissionStatus) {
        val s = Scenario(status)

        assertError(409, "INVALID_STATE", s.request())

        assertEquals(0, dsl.fetchCount(DRAFT, DRAFT.SUBMISSION_ID.eq(s.submission)))
    }

    @Test
    fun `requesting a draft without an authorization record is 422 PRECONDITION_FAILED`() {
        val s = Scenario(authorized = false)

        val fields = assertError(422, "PRECONDITION_FAILED", s.request())

        assertEquals(listOf("authorization"), fields!!.map { it.field })
    }

    @Test
    fun `requesting a draft after a decline resolution is 409 MATTER_DECLINED`() {
        val s = Scenario()
        val match = fixtures.conflictMatch(s.submission, fixtures.conflictRecord(s.firm, s.lawyer))
        dsl
            .update(CONFLICT_MATCH)
            .set(CONFLICT_MATCH.RESOLUTION, ConflictResolution.DECLINE)
            .set(CONFLICT_MATCH.RESOLVED_BY, s.lawyer)
            .set(CONFLICT_MATCH.RESOLVED_AT, OffsetDateTime.now())
            .where(CONFLICT_MATCH.ID.eq(match))
            .execute()

        assertError(409, "MATTER_DECLINED", s.request())
    }

    @Test
    fun `requesting a draft without simplified is 422 VALIDATION_FAILED`() {
        val s = Scenario()

        val fields = assertError(422, "VALIDATION_FAILED", s.request("""{"placeOfTrial":"Toronto"}"""))

        assertEquals(listOf("simplified"), fields!!.map { it.field.substringAfterLast('.') })
    }

    @Test
    fun `requesting another firm's submission is 403`() {
        val s = Scenario()

        assertError(403, "FORBIDDEN", s.request(token = s.otherFirmToken()))
    }

    @Test
    fun `a request creates a queued draft, its job, and one draft_requested event, in one go`() {
        val s = Scenario()

        val draftId = s.requestDraft()

        val draft = draft(draftId)
        assertEquals(DraftStatus.QUEUED, draft.status)
        assertEquals(1, draft.version)
        assertEquals("Toronto", draft.placeOfTrial)
        assertEquals(false, draft.simplified)
        assertEquals(JobStatus.PENDING, jobFor(draftId).status)
        val event = s.events(AuditAction.DRAFT_REQUESTED).single()
        assertEquals(s.lawyer, event.actorId)
        assertEquals(draftId, event.entityId)
        val metadata = jsonMapper.readValue(event.metadata.data(), JsonNode::class.java)!!
        assertEquals(s.submission.toString(), metadata.get("submissionId")!!.stringValue)
        assertEquals(1, metadata.get("draftVersion")!!.intValue)
        assertEquals(AUTHORIZED, s.status())
    }

    @Test
    fun `a request while a draft is queued returns that draft and creates nothing`() {
        val s = Scenario()
        val first = s.requestDraft()

        val second = s.requestDraft()

        assertEquals(first, second)
        assertEquals(1, dsl.fetchCount(DRAFT, DRAFT.SUBMISSION_ID.eq(s.submission)))
        assertEquals(1, s.events(AuditAction.DRAFT_REQUESTED).size)
    }

    // The job

    @Test
    fun `a successful job saves a complete version with its document and moves the submission to drafted`() {
        val s = Scenario()
        val draftId = s.requestDraft()
        llm.complete(toJson(analysis()), model = "local/model-2026", provider = "FakeProvider")

        runJob(draftId)

        val draft = draft(draftId)
        assertEquals(DraftStatus.COMPLETED, draft.status)
        assertEquals("local/model-2026", draft.model)
        assertEquals("FakeProvider", draft.provider)
        assertEquals(PROMPT_VERSION, draft.promptVersion)
        assertEquals(NEGLIGENCE_TEMPLATE.version, draft.templateVersion)
        assertNull(draft.errorCode)
        val stored = jsonMapper.readValue(draft.analysis!!.data(), DraftAnalysis::class.java)!!
        assertEquals(listOf("Exact date of the collision"), stored.gaps)
        assertTrue(draft.body!!.contains("STATEMENT OF CLAIM"))
        assertTrue(draft.body!!.contains("tried at Toronto, Ontario."))
        assertTrue(draft.body!!.contains("TO:     Northgate Property Management Inc."))
        val document = jsonMapper.readValue(draft.document!!.data(), Form14A::class.java)!!
        assertEquals(draft.body, renderForm14AText(document), "The stored document is the one the body was rendered from")
        assertEquals(DRAFTED, s.status())
        val event = s.events(AuditAction.DRAFT_COMPLETED).single()
        assertNull(event.actorId)
        val metadata = jsonMapper.readValue(event.metadata.data(), JsonNode::class.java)!!
        assertEquals(draftId.toString(), metadata.get("draftId")!!.stringValue)
    }

    @Test
    fun `every gap in the analysis appears as a bracketed placeholder in the body`() {
        val s = Scenario()
        val draftId = s.requestDraft()
        val facts = listOf("On [DATE OF THE COLLISION TO BE CONFIRMED], the Defendant's vehicle struck the Plaintiff's.")
        val gaps = listOf("Date of the collision", "Name of the other driver")
        llm.complete(toJson(analysis(materialFacts = facts).also { it["gaps"] = gaps }))

        runJob(draftId)

        val body = draft(draftId).body!!
        assertTrue(body.contains("[DATE OF THE COLLISION TO BE CONFIRMED]"))
        assertTrue(body.contains("[FACT TO OBTAIN: Name of the other driver]"))
        assertFalse(body.contains("[FACT TO OBTAIN: Date of the collision]"), "A placed gap is not added twice")
    }

    @Test
    fun `invalid output after the retry fails the attempt with INVALID_OUTPUT and changes nothing`() {
        val s = Scenario()
        val draftId = s.requestDraft()
        llm.complete("{not json").complete("{still not json")

        val error = assertThrows<JobFailedException> { runJob(draftId) }

        assertEquals("INVALID_OUTPUT", error.code)
        assertEquals(DraftStatus.RUNNING, draft(draftId).status)
        assertEquals(AUTHORIZED, s.status())
    }

    @Test
    fun `a model timeout fails the attempt with TIMEOUT`() {
        val s = Scenario()
        val draftId = s.requestDraft()
        llm.respond(200, llm.completionBody(toJson(analysis())), delayMs = 1_500)

        val error = assertThrows<JobFailedException> { runJob(draftId) }

        assertEquals("TIMEOUT", error.code)
        assertEquals(AUTHORIZED, s.status())
    }

    @Test
    fun `a job that fails for good marks only the draft failed, and the submission can be drafted again`() {
        val s = Scenario()
        val first = s.requestDraft()
        // Only this test's job may run: earlier tests left queued drafts behind.
        dsl
            .update(JOB)
            .set(JOB.STATUS, JobStatus.SUCCEEDED)
            .where(JOB.TYPE.eq(DRAFT_GENERATION_JOB))
            .and(JOB.ENTITY_ID.ne(first))
            .and(JOB.STATUS.eq(JobStatus.PENDING))
            .execute()
        val answersBefore = dsl.fetchSingle(SUBMISSION, SUBMISSION.ID.eq(s.submission)).answers
        repeat(5) { llm.respond(503, """{"error":{"message":"overloaded"}}""") }
        startWorker()

        await("draft status") { draft(first).status == DraftStatus.FAILED }

        assertEquals("PROVIDER_ERROR", draft(first).errorCode)
        assertEquals(AUTHORIZED, s.status())
        assertEquals(answersBefore, dsl.fetchSingle(SUBMISSION, SUBMISSION.ID.eq(s.submission)).answers)
        stopWorkers()
        val retry = s.request()
        assertEquals(202, retry.status, retry.body)
        assertEquals(2, json(retry).get("version")!!.intValue)
    }

    @Test
    fun `a submission that left authorized while the model ran fails the draft and keeps its status`() {
        val s = Scenario()
        val draftId = s.requestDraft()
        s.setStatus(SubmissionStatus.CONFLICT_REVIEW)
        llm.complete(toJson(analysis()))

        runJob(draftId)

        assertEquals(DraftStatus.FAILED, draft(draftId).status)
        assertEquals("SUBMISSION_STATE_CHANGED", draft(draftId).errorCode)
        assertEquals(SubmissionStatus.CONFLICT_REVIEW, s.status())
    }

    @Test
    fun `a template counsel hasn't approved fails the draft without calling the model`() {
        val s = Scenario()
        val draftId = s.requestDraft()
        val requests = llm.requests.size
        val strict = DraftGeneration(dsl, generator, MatterTemplateSelector(requireApproved = true), stateMachine, jsonMapper)

        runJob(draftId, strict)

        assertEquals("TEMPLATE_NOT_APPROVED", draft(draftId).errorCode)
        assertEquals(requests, llm.requests.size)
        assertEquals(AUTHORIZED, s.status())
    }

    @Test
    fun `running a finished draft's job again changes nothing`() {
        val s = Scenario()
        val draftId = s.requestDraft()
        llm.complete(toJson(analysis()))
        runJob(draftId)
        val requests = llm.requests.size

        runJob(draftId)

        assertEquals(requests, llm.requests.size)
        assertEquals(1, s.events(AuditAction.DRAFT_COMPLETED).size)
    }

    // Versions and reads

    @Test
    fun `a second request on a drafted submission creates version 2 and keeps version 1`() {
        val s = Scenario()
        val v1 = s.requestDraft()
        llm.complete(toJson(analysis()))
        runJob(v1)
        val v1Body = draft(v1).body

        val v2 = s.requestDraft()
        llm.complete(toJson(analysis()))
        runJob(v2)

        assertEquals(2, draft(v2).version)
        assertEquals(DraftStatus.COMPLETED, draft(v1).status)
        assertEquals(v1Body, draft(v1).body)
        assertEquals(DRAFTED, s.status())
        val items = json(s.listDrafts()).get("items")!!.values().map { it.get("version")!!.intValue }
        assertEquals(listOf(2, 1), items)
    }

    @Test
    fun `the version list is paginated newest first`() {
        val s = Scenario(DRAFTED)
        (1..3).forEach { fixtures.draft(s.submission, it) }

        val first = json(s.listDrafts("?limit=2"))
        val cursor = first.get("nextCursor")!!.stringValue
        val second = json(s.listDrafts("?limit=2&cursor=$cursor"))

        assertEquals(listOf(3, 2), first.get("items")!!.values().map { it.get("version")!!.intValue })
        assertEquals(listOf(1), second.get("items")!!.values().map { it.get("version")!!.intValue })
        assertNull(second.get("nextCursor"))
        assertError(422, "VALIDATION_FAILED", s.listDrafts("?cursor=nope"))
    }

    @Test
    fun `a completed draft is returned with its analysis, facts to obtain, and a body labelled DRAFT`() {
        val s = Scenario()
        val draftId = s.requestDraft()
        llm.complete(toJson(analysis()))
        runJob(draftId)

        val response = s.getDraft(draftId)

        assertEquals(200, response.status, response.body)
        val body = json(response)
        assertEquals("completed", body.get("status")!!.stringValue)
        assertEquals(1, body.get("version")!!.intValue)
        assertEquals(PROMPT_VERSION, body.get("promptVersion")!!.stringValue)
        assertEquals(listOf("Exact date of the collision"), body.get("factsToObtain")!!.values().map { it.stringValue })
        assertEquals(2, body.get("analysis")!!.get("materialFacts")!!.size())
        assertTrue(body.get("body")!!.stringValue.startsWith("$DRAFT_LABEL\n\n"))
    }

    @Test
    fun `a queued draft is returned without output`() {
        val s = Scenario()
        val draftId = s.requestDraft()

        val body = json(s.getDraft(draftId))

        assertEquals("queued", body.get("status")!!.stringValue)
        assertNull(body.get("body"))
        assertNull(body.get("analysis"))
    }

    @Test
    fun `draft endpoints return 403 for another firm's drafts and 404 for a missing one`() {
        val s = Scenario()
        val draftId = s.requestDraft()
        val other = s.otherFirmToken()

        assertError(403, "FORBIDDEN", s.getDraft(draftId, other))
        assertError(403, "FORBIDDEN", s.listDrafts(token = other))
        assertError(404, "NOT_FOUND", s.getDraft(UUID.randomUUID()))
    }

    // Logs

    @Test
    fun `draft text and client data never reach the logs`() {
        val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        root.addAppender(appender)
        try {
            val s = Scenario()
            val draftId = s.requestDraft()
            llm.complete(toJson(analysis()))
            runJob(draftId)
            s.getDraft(draftId)
            val failed = Scenario().requestDraft()
            llm.complete("$OUTPUT_MARKER {not json").complete("$OUTPUT_MARKER {not json")
            assertThrows<JobFailedException> { runJob(failed) }
        } finally {
            root.detachAppender(appender)
        }

        assertTrue(appender.list.any { it.formattedMessage == "draft generation" })
        val logged =
            appender.list.joinToString("\n") {
                "${it.formattedMessage} ${it.keyValuePairs.orEmpty()} ${it.mdcPropertyMap} ${it.throwableProxy?.message}"
            }
        listOf(OUTPUT_MARKER, IntakePayloads.CLIENT_NAME, "Quixote", "Northgate", "STATEMENT OF CLAIM", "Toronto").forEach {
            assertFalse(logged.contains(it), "Draft or client text in logs: $it")
        }
    }

    private fun startWorker() {
        val fast =
            WorkerSettings(
                concurrency = 1,
                pollInterval = Duration.ofMillis(20),
                lease = Duration.ofSeconds(10),
                shutdownTimeout = Duration.ofSeconds(5),
                retryBaseDelay = Duration.ofMillis(50),
                retryMaxDelay = Duration.ofMillis(200),
            )
        JobWorker(dsl, JobQueue(), listOf(drafting), fast).also {
            workers += it
            it.start()
        }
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
}
