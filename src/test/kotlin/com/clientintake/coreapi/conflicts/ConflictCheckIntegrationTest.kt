package com.clientintake.coreapi.conflicts

import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.db.P0_FIRM_ID
import com.clientintake.coreapi.db.jooq.enums.ConflictResolution
import com.clientintake.coreapi.db.jooq.enums.ConflictStatus
import com.clientintake.coreapi.db.jooq.enums.JobStatus
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import com.clientintake.coreapi.db.jooq.tables.records.ConflictMatchRecord
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_MATCH
import com.clientintake.coreapi.db.jooq.tables.references.JOB
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.db.migrate
import com.clientintake.coreapi.db.seedP0Firm
import com.clientintake.coreapi.intake.IntakePayloads
import com.clientintake.coreapi.jobs.Job
import com.clientintake.coreapi.jobs.JobQueue
import com.clientintake.coreapi.jobs.JobWorker
import com.clientintake.coreapi.jobs.WorkerSettings
import com.clientintake.coreapi.submission.SubmissionStateMachine
import com.clientintake.coreapi.support.Fixtures
import com.clientintake.coreapi.support.TestResponse
import com.clientintake.coreapi.support.connect
import com.clientintake.coreapi.support.postgresContainer
import com.clientintake.coreapi.support.send
import com.clientintake.coreapi.support.withCaptcha
import io.micronaut.http.HttpRequest
import io.micronaut.http.MediaType
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import org.jooq.DSLContext
import org.jooq.JSONB
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * The conflict check job, `POST /submissions/:id/conflicts/check`, and `recheckNeeded` (PRI-25), against a real
 * database. Most tests run the handler directly; the end-to-end ones run it through a [JobWorker].
 */
@Tag("integration")
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConflictCheckIntegrationTest : TestPropertyProvider {
    private val postgres = postgresContainer()

    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    @Inject
    lateinit var dsl: DSLContext

    @Inject
    lateinit var jsonMapper: JsonMapper

    @Inject
    lateinit var conflictCheck: ConflictCheck

    @Inject
    lateinit var conflictList: ConflictList

    @Inject
    lateinit var stateMachine: SubmissionStateMachine

    @Inject
    lateinit var auditLog: AuditLog

    private val queue = JobQueue()
    private val fixtures by lazy { Fixtures(dsl) }
    private val workers = mutableListOf<JobWorker>()

    private val fast =
        WorkerSettings(
            concurrency = 2,
            pollInterval = Duration.ofMillis(20),
            lease = Duration.ofSeconds(10),
            shutdownTimeout = Duration.ofSeconds(5),
            retryBaseDelay = Duration.ofMillis(50),
            retryMaxDelay = Duration.ofMillis(200),
        )

    override fun getProperties(): Map<String, String> {
        postgres.start()
        postgres.connect().use {
            migrate(it)
            seedP0Firm(it, "Test Firm")
        }
        return mapOf(
            "datasources.default.url" to postgres.jdbcUrl,
            "datasources.default.username" to postgres.username,
            "datasources.default.password" to postgres.password,
        )
    }

    @AfterEach
    fun stopWorkers() {
        workers.forEach { it.stop() }
        workers.clear()
    }

    @AfterAll
    fun stop() = postgres.stop()

    /** A firm with a signed-in lawyer and one submission in [status] naming [opposing] and [others]. */
    private inner class Scenario(
        status: SubmissionStatus = SubmissionStatus.CONFLICT_REVIEW,
        clientName: String = "Test Client",
        opposing: List<String> = listOf("Northgate Property"),
        others: List<String> = listOf("Crestline Insurance"),
        val firm: UUID = fixtures.firm(),
    ) {
        val uid = UUID.randomUUID().toString()
        val lawyer = fixtures.lawyer(firm, uid)
        val submission =
            fixtures.submission(firm, status).also { id ->
                val answers = mapOf("opposingParties" to opposing, "othersInvolved" to others)
                dsl
                    .update(SUBMISSION)
                    .set(SUBMISSION.CLIENT_NAME, clientName)
                    .set(SUBMISSION.ANSWERS, JSONB.valueOf(jsonMapper.writeValueAsString(answers)))
                    .where(SUBMISSION.ID.eq(id))
                    .execute()
            }

        fun addEntry(
            name: String,
            aliases: List<String> = emptyList(),
        ): UUID {
            val body = jsonMapper.writeValueAsString(mapOf("name" to name, "relationship" to "adverse_party", "aliases" to aliases))
            val response = client.send(HttpRequest.POST("/conflicts", body).bearerAuth("valid-$uid"))
            assertEquals(201, response.status, response.body)
            return UUID.fromString(json(response).get("id")!!.stringValue)
        }

        fun renameEntry(
            id: UUID,
            name: String,
        ) = assertEquals(
            200,
            client.send(HttpRequest.PATCH("/conflicts/$id", """{"name":"$name"}""").bearerAuth("valid-$uid")).status,
        )

        fun deleteEntry(id: UUID) =
            assertEquals(204, client.send(HttpRequest.DELETE<Any>("/conflicts/$id").bearerAuth("valid-$uid")).status)

        fun runCheck() = conflictCheck.handle(Job(UUID.randomUUID(), CONFLICT_CHECK_JOB, submission, 1))

        fun recheck(token: String = "valid-$uid") =
            client.send(HttpRequest.POST("/submissions/$submission/conflicts/check", "").bearerAuth(token))

        /** Every match row, oldest first, superseded ones included. */
        fun matches(): List<ConflictMatchRecord> =
            dsl
                .selectFrom(CONFLICT_MATCH)
                .where(CONFLICT_MATCH.SUBMISSION_ID.eq(submission))
                .orderBy(CONFLICT_MATCH.CREATED_AT, CONFLICT_MATCH.ID)
                .fetch()

        fun current() = matches().filter { it.supersededAt == null }

        fun resolve(
            matchId: UUID,
            resolution: ConflictResolution = ConflictResolution.NO_CONFLICT,
        ) = dsl
            .update(CONFLICT_MATCH)
            .set(CONFLICT_MATCH.RESOLUTION, resolution)
            .set(CONFLICT_MATCH.RESOLVED_BY, lawyer)
            .set(CONFLICT_MATCH.RESOLVED_AT, DSL.currentOffsetDateTime())
            .where(CONFLICT_MATCH.ID.eq(matchId))
            .execute()

        fun row() = dsl.selectFrom(SUBMISSION).where(SUBMISSION.ID.eq(submission)).fetchSingle()

        fun events() = auditLog.eventsFor(dsl, firm, AuditEntity.SUBMISSION, submission)

        fun jobs() = dsl.selectFrom(JOB).where(JOB.TYPE.eq(CONFLICT_CHECK_JOB), JOB.ENTITY_ID.eq(submission)).fetch()

        fun detail(): JsonNode = json(client.send(HttpRequest.GET<Any>("/submissions/$submission").bearerAuth("valid-$uid")))

        fun summary(): JsonNode =
            json(client.send(HttpRequest.GET<Any>("/submissions?limit=100").bearerAuth("valid-$uid")))
                .get("items")!!
                .values()
                .single { it.get("id")!!.stringValue == submission.toString() }

        /** `recheckNeeded` from the list and the detail endpoints, which must agree. */
        fun recheckNeeded(): Boolean {
            val fromList = summary().get("recheckNeeded")!!.booleanValue
            assertEquals(fromList, detail().get("recheckNeeded")!!.booleanValue)
            return fromList
        }
    }

    private fun json(response: TestResponse): JsonNode = jsonMapper.readValue(response.body, JsonNode::class.java)!!

    private fun startWorker(handler: ConflictCheck = conflictCheck) =
        JobWorker(dsl, queue, listOf(handler), fast).also {
            workers += it
            it.start()
        }

    private fun <T> await(
        what: String,
        read: () -> T,
        done: (T) -> Boolean,
    ): T {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (true) {
            val value = read()
            if (done(value)) return value
            if (System.nanoTime() > deadline) throw AssertionError("$what: still $value")
            Thread.sleep(25)
        }
    }

    // Automatic check

    @Test
    fun `a new intake submission gets a completed check without anyone acting`() {
        val lawyerUid = UUID.randomUUID().toString()
        fixtures.lawyer(P0_FIRM_ID, lawyerUid)
        val entry =
            json(
                client.send(
                    HttpRequest
                        .POST("/conflicts", """{"name":"Northgate Property Management","relationship":"current_client"}""")
                        .bearerAuth("valid-$lawyerUid"),
                ),
            ).get("id")!!.stringValue
        val response =
            client.send(
                HttpRequest
                    .POST("/public/intake", IntakePayloads.toJson(IntakePayloads.request()))
                    .contentType(MediaType.APPLICATION_JSON_TYPE)
                    .withCaptcha(),
            )
        assertEquals(201, response.status, response.body)
        val id = UUID.fromString(json(response).get("reference")!!.stringValue)

        startWorker()

        val submission =
            await("conflict status", { dsl.selectFrom(SUBMISSION).where(SUBMISSION.ID.eq(id)).fetchSingle() }) {
                it.conflictStatus != ConflictStatus.PENDING
            }
        assertEquals(ConflictStatus.REVIEW_NEEDED, submission.conflictStatus)
        assertNotNull(submission.conflictCheckedAt)
        assertEquals(SubmissionStatus.NEW, submission.status)
        val match = dsl.selectFrom(CONFLICT_MATCH).where(CONFLICT_MATCH.SUBMISSION_ID.eq(id)).fetchSingle()
        assertEquals(entry, match.recordId.toString())
        assertEquals("Northgate Property Management Inc.", match.enteredName)
        assertNull(match.resolution)
        await("job", {
            dsl
                .selectFrom(JOB)
                .where(JOB.ENTITY_ID.eq(id))
                .fetchSingle()
                .status
        }) { it == JobStatus.SUCCEEDED }
    }

    @Test
    fun `a submission matching no entry is clear`() {
        val s = Scenario()
        s.addEntry("Unrelated Holdings")

        s.runCheck()

        assertEquals(ConflictStatus.CLEAR, s.row().conflictStatus)
        assertNotNull(s.row().conflictCheckedAt)
        assertEquals(emptyList<ConflictMatchRecord>(), s.matches())
    }

    @Test
    fun `the client, opposing parties, and others involved are all checked, on names and aliases`() {
        val s = Scenario(clientName = "Zed Client", opposing = listOf("Northgate Property"), others = listOf("Crestline Insurance"))
        val client = s.addEntry("Zed Client")
        val opposing = s.addEntry("Northgate Property")
        val other = s.addEntry("Something Else", aliases = listOf("Crestline Insurance"))

        s.runCheck()

        assertEquals(ConflictStatus.REVIEW_NEEDED, s.row().conflictStatus)
        assertEquals(
            setOf(client to "Zed Client", opposing to "Northgate Property", other to "Crestline Insurance"),
            s.matches().map { it.recordId to it.enteredName }.toSet(),
        )
        assertTrue(s.matches().all { it.resolution == null })
    }

    @Test
    fun `soft-deleted entries are never matched`() {
        val s = Scenario()
        val active = s.addEntry("Northgate Property")
        s.deleteEntry(s.addEntry("Crestline Insurance"))

        s.runCheck()

        assertEquals(listOf(active), s.matches().map { it.recordId })
    }

    @Test
    fun `another firm's entries are never matched`() {
        val other = Scenario()
        other.addEntry("Northgate Property")
        val s = Scenario()

        s.runCheck()

        assertEquals(ConflictStatus.CLEAR, s.row().conflictStatus)
    }

    @Test
    fun `running the same check twice changes nothing but the check time`() {
        val s = Scenario()
        s.addEntry("Northgate Property")
        s.runCheck()
        val first = s.matches()
        val checkedAt = s.row().conflictCheckedAt!!

        s.runCheck()

        assertEquals(first, s.matches())
        assertEquals(ConflictStatus.REVIEW_NEEDED, s.row().conflictStatus)
        assertTrue(s.row().conflictCheckedAt!! > checkedAt)
    }

    // Re-run reconciliation

    @Test
    fun `a re-run keeps resolutions that still apply, supersedes stale matches, and adds new ones unresolved`() {
        val s = Scenario()
        s.addEntry("Northgate Property")
        val crestline = s.addEntry("Crestline Insurance")
        s.runCheck()
        val (kept, stale) = s.matches().partition { it.enteredName == "Northgate Property" }
        s.resolve(kept.single().id!!, ConflictResolution.CONSENT)
        s.deleteEntry(crestline)
        val added = s.addEntry("Test Client")

        s.runCheck()

        val after = s.matches().associateBy { it.id }
        val keptAfter = after.getValue(kept.single().id!!)
        assertEquals(ConflictResolution.CONSENT, keptAfter.resolution)
        assertNull(keptAfter.supersededAt)
        val staleAfter = after.getValue(stale.single().id!!)
        assertNotNull(staleAfter.supersededAt, "stale match is kept, marked superseded")
        assertEquals(crestline, staleAfter.recordId)
        val new = s.current().single { it.recordId == added }
        assertNull(new.resolution)
        assertEquals(3, after.size)
        assertEquals(ConflictStatus.REVIEW_NEEDED, s.row().conflictStatus)
    }

    @Test
    fun `a superseded resolution is kept, and a match that comes back starts unresolved`() {
        val s = Scenario()
        val entry = s.addEntry("Northgate Property")
        s.runCheck()
        val first = s.matches().single()
        s.resolve(first.id!!)
        s.renameEntry(entry, "Someone Else")
        s.runCheck()
        s.renameEntry(entry, "Northgate Property")

        s.runCheck()

        val (old, current) = s.matches().partition { it.id == first.id }
        assertEquals(ConflictResolution.NO_CONFLICT, old.single().resolution)
        assertNotNull(old.single().supersededAt)
        assertNull(current.single().resolution)
        assertEquals(ConflictStatus.REVIEW_NEEDED, s.row().conflictStatus)
    }

    @Test
    fun `status is resolved when every current match is resolved`() {
        val s = Scenario()
        s.addEntry("Northgate Property")
        s.addEntry("Crestline Insurance")
        s.runCheck()
        s.matches().forEach { s.resolve(it.id!!) }

        s.runCheck()

        assertEquals(ConflictStatus.RESOLVED, s.row().conflictStatus)
    }

    @Test
    fun `status is clear when every earlier match is superseded`() {
        val s = Scenario()
        val entry = s.addEntry("Northgate Property")
        s.runCheck()
        s.deleteEntry(entry)

        s.runCheck()

        assertEquals(ConflictStatus.CLEAR, s.row().conflictStatus)
        assertNotNull(s.matches().single().supersededAt)
    }

    // Authorized submissions

    @Test
    fun `an authorized submission with a new unresolved match moves back to conflict_review with an audit event`() {
        val s = Scenario(status = SubmissionStatus.AUTHORIZED)
        s.addEntry("Northgate Property")

        s.runCheck()

        assertEquals(SubmissionStatus.CONFLICT_REVIEW, s.row().status)
        assertEquals(ConflictStatus.REVIEW_NEEDED, s.row().conflictStatus)
        val event = s.events().single()
        assertEquals(AuditAction.SUBMISSION_REOPENED_FOR_CONFLICTS, event.action)
        assertNull(event.actorId, "system action")
        val metadata = jsonMapper.readValue(event.metadata.data(), JsonNode::class.java)!!
        assertEquals("authorized", metadata.get("fromStatus")!!.stringValue)
        assertEquals("conflict_review", metadata.get("toStatus")!!.stringValue)
        assertEquals(
            listOf(
                s
                    .matches()
                    .single()
                    .id
                    .toString(),
            ),
            metadata.get("matchIds")!!.values().map { it.stringValue },
        )
    }

    @Test
    fun `an authorized submission whose matches all still apply stays authorized`() {
        val s = Scenario()
        s.addEntry("Northgate Property")
        s.runCheck()
        s.resolve(s.matches().single().id!!)
        dsl
            .update(SUBMISSION)
            .set(SUBMISSION.STATUS, SubmissionStatus.AUTHORIZED)
            .where(SUBMISSION.ID.eq(s.submission))
            .execute()

        s.runCheck()

        assertEquals(SubmissionStatus.AUTHORIZED, s.row().status)
        assertEquals(ConflictStatus.RESOLVED, s.row().conflictStatus)
        assertEquals(emptyList<Any>(), s.events())
    }

    // Failure

    @Test
    fun `a job that fails every retry sets failed and leaves the submission untouched`() {
        val s = Scenario()
        s.addEntry("Northgate Property")
        s.runCheck()
        s.resolve(s.matches().single().id!!)
        s.recheck()
        val before = s.row()
        val matchesBefore = s.matches()
        val broken =
            ConflictCheck(
                dsl,
                conflictList,
                object : ConflictMatcher {
                    override fun match(
                        enteredNames: List<String>,
                        records: List<ConflictCandidate>,
                    ) = throw IllegalStateException("matcher down")
                },
                stateMachine,
                queue,
                jsonMapper,
            )

        startWorker(broken)

        val job = await("job", { s.jobs().single { it.status != JobStatus.SUCCEEDED } }) { it.status == JobStatus.FAILED }
        assertEquals(job.maxAttempts, job.attempts)
        val after = await("conflict status", { s.row() }) { it.conflictStatus == ConflictStatus.FAILED }
        before.conflictStatus = ConflictStatus.FAILED
        assertEquals(before, after)
        assertEquals(matchesBefore, s.matches())
    }

    @Test
    fun `a failed job doesn't overwrite pending once a newer check is queued`() {
        val s = Scenario()
        s.recheck()

        conflictCheck.onFailed(Job(UUID.randomUUID(), CONFLICT_CHECK_JOB, s.submission, 5))

        assertEquals(ConflictStatus.PENDING, s.row().conflictStatus)
    }

    // POST /submissions/:id/conflicts/check

    @Test
    fun `re-run sets pending, queues a check, and returns 202 with the job ID`() {
        val s = Scenario()
        s.runCheck()

        val response = s.recheck()

        assertEquals(202, response.status, response.body)
        val job = s.jobs().single()
        assertEquals("""{"jobId":"${job.id}"}""", response.body)
        assertEquals(JobStatus.PENDING, job.status)
        assertEquals(ConflictStatus.PENDING, s.row().conflictStatus)
    }

    @Test
    fun `re-run while a check is pending returns that check and doesn't queue a second job`() {
        val s = Scenario()

        val first = s.recheck()
        val second = s.recheck()

        assertEquals(202, second.status, second.body)
        assertEquals(first.body, second.body)
        assertEquals(1, s.jobs().size)
    }

    @Test
    fun `re-run queues a new job once the earlier one has finished`() {
        val s = Scenario()
        s.recheck()
        startWorker()
        await("conflict status", { s.row().conflictStatus }) { it != ConflictStatus.PENDING }
        await("job", { s.jobs().single().status }) { it == JobStatus.SUCCEEDED }

        assertEquals(202, s.recheck().status)

        assertEquals(2, s.jobs().size)
    }

    @Test
    fun `re-run on another firm's submission returns 403 and queues nothing`() {
        val s = Scenario()
        val other = Scenario()

        val response = s.recheck("valid-${other.uid}")

        assertEquals(403, response.status, response.body)
        assertTrue(response.body.contains("\"FORBIDDEN\""))
        assertEquals(0, s.jobs().size)
    }

    @Test
    fun `re-run by staff returns 403`() {
        val s = Scenario()
        val staffUid = UUID.randomUUID().toString()
        fixtures.staff(s.firm, staffUid)

        assertEquals(403, s.recheck("valid-$staffUid").status)
        assertEquals(0, s.jobs().size)
    }

    @Test
    fun `re-run of an unknown submission returns 404, and without a token 401`() {
        val s = Scenario()
        val unknown = HttpRequest.POST("/submissions/${UUID.randomUUID()}/conflicts/check", "")

        assertEquals(404, client.send(unknown.bearerAuth("valid-${s.uid}")).status)
        assertEquals(401, client.send(HttpRequest.POST("/submissions/${s.submission}/conflicts/check", "")).status)
    }

    // recheckNeeded

    @Test
    fun `edit list, then re-check needed, then re-run - recheckNeeded flips on and back off`() {
        val s = Scenario()
        val entry = s.addEntry("Unrelated Holdings")
        startWorker()
        s.recheck()
        await("check", { s.row().conflictStatus }) { it != ConflictStatus.PENDING }
        assertFalse(s.recheckNeeded())
        assertEquals(ConflictStatus.CLEAR, s.row().conflictStatus)

        s.renameEntry(entry, "Northgate Property")
        assertTrue(s.recheckNeeded())

        assertEquals(202, s.recheck().status)
        await("check", { s.row().conflictStatus }) { it != ConflictStatus.PENDING }
        assertFalse(s.recheckNeeded())
        assertEquals(ConflictStatus.REVIEW_NEEDED, s.row().conflictStatus)
        assertEquals("review_needed", s.summary().get("conflictStatus")!!.stringValue)
    }

    @ParameterizedTest
    @ValueSource(strings = ["create", "update", "delete"])
    fun `recheckNeeded turns true after any conflict list change`(change: String) {
        val s = Scenario()
        val entry = s.addEntry("Unrelated Holdings")
        s.runCheck()
        assertFalse(s.recheckNeeded())

        when (change) {
            "create" -> s.addEntry("Another Entry")
            "update" -> s.renameEntry(entry, "Renamed Entry")
            "delete" -> s.deleteEntry(entry)
        }

        assertTrue(s.recheckNeeded())
    }

    @Test
    fun `recheckNeeded is false before the first check and while a check is pending`() {
        val s = Scenario()
        s.addEntry("Unrelated Holdings")
        assertFalse(s.recheckNeeded(), "never checked")

        s.runCheck()
        s.addEntry("Another Entry")
        assertTrue(s.recheckNeeded())
        s.recheck()

        assertFalse(s.recheckNeeded(), "a check is pending")
    }
}
