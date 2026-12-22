package com.clientintake.coreapi.submission

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clientintake.coreapi.db.jooq.enums.AttachmentCategory
import com.clientintake.coreapi.db.jooq.enums.ConflictMatterStatus
import com.clientintake.coreapi.db.jooq.enums.ConflictResolution
import com.clientintake.coreapi.db.jooq.enums.ConflictStatus
import com.clientintake.coreapi.db.jooq.enums.MatterType
import com.clientintake.coreapi.db.jooq.enums.ScanStatus
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import com.clientintake.coreapi.db.jooq.tables.references.ATTACHMENT
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_MATCH
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_RECORD
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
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
import org.jooq.JSONB
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.LoggerFactory
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** GET /submissions and GET /submissions/:id over HTTP, with [FakeTokenVerifier] and a real database. */
@Tag("integration")
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SubmissionQueueIntegrationTest : TestPropertyProvider {
    private val database = TestPostgres.migratedDatabase()

    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    @Inject
    lateinit var dsl: DSLContext

    @Inject
    lateinit var jsonMapper: JsonMapper

    private val fixtures by lazy { Fixtures(dsl) }

    override fun getProperties(): Map<String, String> = database.properties()

    /** A firm with a signed-in staff user. Each instance is an isolated tenant. */
    private inner class Firm {
        val id = fixtures.firm()
        val uid = UUID.randomUUID().toString()
        val user = fixtures.staff(id, uid)

        fun get(path: String) = client.send(HttpRequest.GET<Any>(path).bearerAuth("valid-$uid"))

        fun patch(
            path: String,
            body: String,
        ) = client.send(HttpRequest.PATCH(path, body).bearerAuth("valid-$uid"))

        fun delete(path: String) = client.send(HttpRequest.DELETE<Any>(path).bearerAuth("valid-$uid"))

        /** The IDs on one page of `GET /submissions?[query]`, in order, and its next cursor. */
        fun page(query: String = ""): Pair<List<UUID>, String?> {
            val response = get("/submissions?$query")
            assertEquals(200, response.status, response.body)
            val json = json(response)
            return json.field("items").values().map { UUID.fromString(it.field("id").stringValue) } to json.get("nextCursor")?.stringValue
        }

        fun ids(query: String) = page(query).first.toSet()

        fun submission(
            status: SubmissionStatus = SubmissionStatus.NEW,
            conflictStatus: ConflictStatus = ConflictStatus.PENDING,
            matterType: MatterType = MatterType.PI_MOTOR_VEHICLE,
            assignedTo: UUID? = null,
            createdAt: OffsetDateTime? = null,
        ): UUID {
            val sub = fixtures.submission(id, status)
            dsl
                .update(SUBMISSION)
                .set(SUBMISSION.CONFLICT_STATUS, conflictStatus)
                .set(SUBMISSION.MATTER_TYPE, matterType)
                .set(SUBMISSION.ASSIGNED_TO, assignedTo)
                .apply { if (createdAt != null) set(SUBMISSION.CREATED_AT, createdAt) }
                .where(SUBMISSION.ID.eq(sub))
                .execute()
            return sub
        }
    }

    private fun json(response: TestResponse): JsonNode = jsonMapper.readValue(response.body, JsonNode::class.java)!!

    private fun JsonNode.field(name: String): JsonNode = get(name) ?: throw AssertionError("No field $name in $this")

    private fun JsonNode.item(index: Int): JsonNode = get(index) ?: throw AssertionError("No item $index in $this")

    private fun JsonNode.keys(): Set<String> = entries().map { it.key }.toSet()

    private fun assertError(
        status: Int,
        code: String,
        response: TestResponse,
    ) {
        assertEquals(status, response.status, response.body)
        assertEquals(code, json(response).field("error").field("code").stringValue, response.body)
    }

    // 401

    @ParameterizedTest
    @ValueSource(strings = ["", "expired", "revoked", "garbage"])
    fun `list and detail without a valid token return 401`(token: String) {
        val submission = Firm().submission()

        listOf("/submissions", "/submissions/$submission").forEach { path ->
            val request = HttpRequest.GET<Any>(path).apply { if (token.isNotEmpty()) bearerAuth(token) }
            assertError(401, "UNAUTHENTICATED", client.send(request))
        }
    }

    // Firm scoping

    @Test
    fun `the list holds only the signed-in user's firm's submissions`() {
        val mine = Firm()
        val theirs = Firm()
        val a = mine.submission()
        val b = mine.submission()
        theirs.submission()

        assertEquals(setOf(a, b), mine.ids(""))
    }

    @Test
    fun `another firm's submission returns 403 and a missing one 404`() {
        val theirs = Firm().submission()

        assertError(403, "FORBIDDEN", Firm().get("/submissions/$theirs"))
        assertError(404, "NOT_FOUND", Firm().get("/submissions/${UUID.randomUUID()}"))
    }

    @Test
    fun `filtering by another firm's user returns nothing`() {
        val mine = Firm()
        val outsider = fixtures.staff(fixtures.firm())
        mine.submission(assignedTo = mine.user)

        assertEquals(emptySet<UUID>(), mine.ids("assignedTo=$outsider"))
    }

    // Filters

    @Test
    fun `each filter works alone and combined`() {
        val f = Firm()
        val lawyer = fixtures.lawyer(f.id)
        val a = f.submission()
        val b = f.submission(SubmissionStatus.TRIAGE, matterType = MatterType.PI_SLIP_AND_FALL, assignedTo = lawyer)
        val c = f.submission(SubmissionStatus.CONFLICT_REVIEW, ConflictStatus.REVIEW_NEEDED, assignedTo = lawyer)
        val d = f.submission(SubmissionStatus.CONFLICT_REVIEW, ConflictStatus.CLEAR, MatterType.PI_SLIP_AND_FALL, f.user)

        val cases =
            mapOf(
                "" to setOf(a, b, c, d),
                "status=conflict_review" to setOf(c, d),
                "conflictStatus=pending" to setOf(a, b),
                "assignedTo=$lawyer" to setOf(b, c),
                "matterType=pi_slip_and_fall" to setOf(b, d),
                "status=conflict_review&assignedTo=$lawyer" to setOf(c),
                "status=conflict_review&conflictStatus=clear" to setOf(d),
                "matterType=pi_slip_and_fall&assignedTo=$lawyer" to setOf(b),
                "status=conflict_review&conflictStatus=review_needed&assignedTo=$lawyer&matterType=pi_motor_vehicle" to setOf(c),
                "status=declined" to emptySet(),
                "status=triage&conflictStatus=clear" to emptySet(),
            )
        cases.forEach { (query, expected) -> assertEquals(expected, f.ids(query), query) }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "status=CONFLICT_REVIEW", "status=", "conflictStatus=done", "assignedTo=not-a-uuid", "matterType=wills",
            "limit=0", "limit=101", "limit=x", "cursor=not-a-cursor",
        ],
    )
    fun `an invalid filter, limit, or cursor returns 422`(query: String) {
        val response = Firm().get("/submissions?$query")

        assertError(422, "VALIDATION_FAILED", response)
        assertEquals(
            query.substringBefore('='),
            json(response)
                .field("error")
                .field("fields")
                .item(0)
                .field("field")
                .stringValue,
        )
    }

    // Pagination

    @Test
    fun `pages run newest first, break ties by id, and end without a cursor`() {
        val f = Firm()
        val base = OffsetDateTime.now(ZoneOffset.UTC).minusDays(1)
        // Three share a timestamp, so the page boundary falls inside a tie. Postgres orders UUIDs as unsigned bytes,
        // which matches their string order (not java.util.UUID.compareTo).
        val created = listOf(base, base.plusMinutes(1), base.plusMinutes(1), base.plusMinutes(1), base.plusMinutes(2))
        val expected =
            created
                .map { at -> f.submission(createdAt = at) to at }
                .sortedWith(compareByDescending<Pair<UUID, OffsetDateTime>> { it.second }.thenByDescending { it.first.toString() })
                .map { it.first }

        val seen = mutableListOf<UUID>()
        var cursor: String? = null
        var pages = 0
        do {
            val (ids, next) = f.page("limit=2" + (cursor?.let { "&cursor=$it" } ?: ""))
            seen += ids
            cursor = next
            pages++
        } while (cursor != null)

        assertEquals(expected, seen)
        assertEquals(3, pages)
    }

    @Test
    fun `pagination is stable when new submissions arrive between pages`() {
        val f = Firm()
        val base = OffsetDateTime.now(ZoneOffset.UTC).minusHours(1)
        val original = (0 until 5).map { f.submission(createdAt = base.minusMinutes(it.toLong())) }

        val (first, cursor) = f.page("limit=2")
        val arrived = listOf(f.submission(), f.submission())
        val (second, cursor2) = f.page("limit=2&cursor=$cursor")
        val (third, end) = f.page("limit=2&cursor=$cursor2")

        assertEquals(original, first + second + third)
        assertNull(end)
        assertTrue(f.ids("limit=2").containsAll(arrived))
    }

    @Test
    fun `the default page size is 25`() {
        val f = Firm()
        repeat(26) { f.submission() }

        val (ids, next) = f.page()

        assertEquals(25, ids.size)
        assertTrue(next != null)
    }

    // List and detail shape

    @Test
    fun `list items hold the summary fields only, never answers or narrative`() {
        val f = Firm()
        val lawyer = fixtures.lawyer(f.id)
        val submission = f.submission(SubmissionStatus.TRIAGE, assignedTo = lawyer)
        dsl
            .update(SUBMISSION)
            .set(SUBMISSION.ANSWERS, JSONB.valueOf("""{"narrative":"Secret narrative text"}"""))
            .where(SUBMISSION.ID.eq(submission))
            .execute()

        val response = f.get("/submissions")
        val item = json(response).field("items").item(0)

        assertFalse(response.body.contains("Secret narrative"), response.body)
        assertFalse(response.body.contains("answers"), response.body)
        assertEquals(
            setOf(
                "id",
                "reference",
                "clientName",
                "matterType",
                "status",
                "conflictStatus",
                "recheckNeeded",
                "assignedTo",
                "assigneeName",
                "createdAt",
            ),
            item.keys(),
        )
        assertEquals(submission.toString(), item.field("reference").stringValue)
        assertEquals("Test Client", item.field("clientName").stringValue)
        assertEquals("pi_motor_vehicle", item.field("matterType").stringValue)
        assertEquals("triage", item.field("status").stringValue)
        assertEquals("pending", item.field("conflictStatus").stringValue)
        assertEquals(lawyer.toString(), item.field("assignedTo").stringValue)
        assertEquals("Test Lawyer", item.field("assigneeName").stringValue)
    }

    @Test
    fun `detail returns client info, answers, attachments, matches, authorization, and drafts`() {
        val f = Firm()
        val lawyer = fixtures.lawyer(f.id)
        val submission = f.submission(SubmissionStatus.DRAFTED, ConflictStatus.RESOLVED, assignedTo = lawyer)
        dsl
            .update(SUBMISSION)
            .set(SUBMISSION.ANSWERS, JSONB.valueOf("""{"incidentDate":"2026-01-02","othersInvolved":["Sam Roe"]}"""))
            .set(SUBMISSION.QUESTIONS, JSONB.valueOf(QUESTIONS))
            .set(SUBMISSION.CLIENT_PHONE, "416-555-0100")
            .set(SUBMISSION.CONFLICT_CHECKED_AT, OffsetDateTime.now())
            .where(SUBMISSION.ID.eq(submission))
            .execute()
        val attachment = fixtures.attachment(f.id, submission, AttachmentCategory.INCOME)
        dsl
            .update(ATTACHMENT)
            .set(ATTACHMENT.SCAN_STATUS, ScanStatus.CLEAN)
            .where(ATTACHMENT.ID.eq(attachment))
            .execute()
        fixtures.attachment(f.id) // not linked to this submission
        val record = fixtures.conflictRecord(f.id, lawyer)
        setMatter(record, ConflictMatterStatus.CLOSED, "Pat Counsel")
        val match = fixtures.conflictMatch(submission, record)
        dsl
            .update(CONFLICT_MATCH)
            .set(CONFLICT_MATCH.RESOLUTION, ConflictResolution.CONSENT)
            .set(CONFLICT_MATCH.RESOLVED_BY, lawyer)
            .set(CONFLICT_MATCH.RESOLVED_AT, OffsetDateTime.now())
            .where(CONFLICT_MATCH.ID.eq(match))
            .execute()
        val oldAuthorization = fixtures.authorization(submission, lawyer)
        val authorization = fixtures.authorization(submission, lawyer)
        val v1 = fixtures.draft(submission, version = 1)
        val v2 = fixtures.draft(submission, version = 2)
        fixtures.certification(v1, lawyer)

        val response = f.get("/submissions/$submission")

        assertEquals(200, response.status, response.body)
        val body = json(response)
        assertEquals(
            setOf(
                "id",
                "reference",
                "matterType",
                "status",
                "conflictStatus",
                "conflictCheckedAt",
                "conflictCheckNoOtherParties",
                "recheckNeeded",
                "assignedTo",
                "assigneeName",
                "createdAt",
                "client",
                "answers",
                "questions",
                "disclaimerAcknowledgedAt",
                "attachments",
                "conflictMatches",
                "authorization",
                "drafts",
            ),
            body.keys(),
        )
        assertEquals("drafted", body.field("status").stringValue)
        assertEquals("resolved", body.field("conflictStatus").stringValue)
        assertEquals(
            """{"name":"Test Client","email":"client@example.test","phone":"416-555-0100"}""",
            jsonMapper.writeValueAsString(body.field("client")),
        )
        assertEquals(
            """{"incidentDate":"2026-01-02","othersInvolved":["Sam Roe"]}""",
            jsonMapper.writeValueAsString(body.field("answers")),
        )
        // In the stored order, which isn't alphabetical.
        assertEquals(QUESTIONS, jsonMapper.writeValueAsString(body.field("questions")))

        val attachments = body.field("attachments")
        assertEquals(1, attachments.size())
        assertEquals(setOf("id", "filename", "mime", "size", "scanStatus", "category", "createdAt"), attachments.item(0).keys())
        assertEquals(attachment.toString(), attachments.item(0).field("id").stringValue)
        assertEquals("clean", attachments.item(0).field("scanStatus").stringValue)
        assertEquals("income", attachments.item(0).field("category").stringValue)

        val matchJson = body.field("conflictMatches").item(0)
        assertEquals(match.toString(), matchJson.field("id").stringValue)
        assertEquals("consent", matchJson.field("resolution").stringValue)
        assertEquals(lawyer.toString(), matchJson.field("resolvedBy").stringValue)
        assertEquals(
            """{"id":"$record","name":"Jane Doe","relationship":"former_client","fileNumber":"F-1",""" +
                """"matterStatus":"closed","responsibleLawyer":"Pat Counsel"}""",
            jsonMapper.writeValueAsString(matchJson.field("record")),
        )
        assertNull(matchJson.get("supersededAt"))

        assertEquals(
            authorization.toString(),
            body.field("authorization").field("id").stringValue,
            "latest of $oldAuthorization, $authorization",
        )
        assertEquals("Test Lawyer", body.field("authorization").field("lawyerName").stringValue)
        assertEquals("12345A", body.field("authorization").field("lsoNumber").stringValue)

        val drafts = body.field("drafts").values().toList()
        assertEquals(listOf(v2.toString(), v1.toString()), drafts.map { it.field("id").stringValue })
        assertNull(drafts[0].get("certifiedAt"))
        assertTrue(drafts[1].get("certifiedAt") != null)
        assertEquals(setOf("id", "version", "status", "createdAt", "certifiedAt"), drafts[1].keys())
    }

    private fun setMatter(
        record: UUID,
        matterStatus: ConflictMatterStatus?,
        responsibleLawyer: String?,
    ) = dsl
        .update(CONFLICT_RECORD)
        .set(CONFLICT_RECORD.MATTER_STATUS, matterStatus)
        .set(CONFLICT_RECORD.RESPONSIBLE_LAWYER, responsibleLawyer)
        .where(CONFLICT_RECORD.ID.eq(record))
        .execute()

    /** The `record` of the submission's only conflict match. */
    private fun Firm.matchedRecord(submission: UUID): JsonNode {
        val response = get("/submissions/$submission")
        assertEquals(200, response.status, response.body)
        val matches = json(response).field("conflictMatches")
        assertEquals(1, matches.size())
        return matches.item(0).field("record")
    }

    @Test
    fun `a match shows its entry's values as edited after the match was made`() {
        val f = Firm()
        val submission = f.submission(SubmissionStatus.CONFLICT_REVIEW)
        val record = fixtures.conflictRecord(f.id, f.user)
        setMatter(record, ConflictMatterStatus.OPEN, "Pat Counsel")
        fixtures.conflictMatch(submission, record)

        val edit = f.patch("/conflicts/$record", """{"matterStatus":"closed","responsibleLawyer":"Lee Counsel"}""")
        assertEquals(200, edit.status, edit.body)

        val json = f.matchedRecord(submission)
        assertEquals("closed", json.field("matterStatus").stringValue)
        assertEquals("Lee Counsel", json.field("responsibleLawyer").stringValue)
    }

    @Test
    fun `a match whose entry was deleted from the list still shows its matter status and responsible lawyer`() {
        val f = Firm()
        val submission = f.submission(SubmissionStatus.CONFLICT_REVIEW)
        val record = fixtures.conflictRecord(f.id, f.user)
        setMatter(record, ConflictMatterStatus.OPEN, "Pat Counsel")
        fixtures.conflictMatch(submission, record)

        val delete = f.delete("/conflicts/$record")
        assertEquals(204, delete.status, delete.body)

        val json = f.matchedRecord(submission)
        assertEquals(record.toString(), json.field("id").stringValue)
        assertEquals("open", json.field("matterStatus").stringValue)
        assertEquals("Pat Counsel", json.field("responsibleLawyer").stringValue)
    }

    @Test
    fun `a match's unset matter status and responsible lawyer are omitted like other null fields`() {
        val f = Firm()
        val submission = f.submission(SubmissionStatus.CONFLICT_REVIEW)
        fixtures.conflictMatch(submission, fixtures.conflictRecord(f.id, f.user, fileNumber = null))

        assertEquals(setOf("id", "name", "relationship"), f.matchedRecord(submission).keys())
    }

    @Test
    fun `detail never returns storage keys or file URLs`() {
        val f = Firm()
        val submission = f.submission()
        val attachment = fixtures.attachment(f.id, submission)
        val storageKey =
            dsl
                .select(ATTACHMENT.STORAGE_KEY)
                .from(ATTACHMENT)
                .where(ATTACHMENT.ID.eq(attachment))
                .fetchSingle()
                .value1()!!

        val response = f.get("/submissions/$submission")

        assertEquals(200, response.status, response.body)
        assertFalse(response.body.contains(storageKey), response.body)
        listOf("storageKey", "url", "Url").forEach { assertFalse(response.body.contains(it), response.body) }
    }

    @Test
    fun `a new submission's detail has empty lists and no authorization`() {
        val f = Firm()
        val body = json(f.get("/submissions/${f.submission()}"))

        assertEquals(0, body.field("attachments").size())
        assertEquals(0, body.field("conflictMatches").size())
        assertEquals(0, body.field("drafts").size())
        assertNull(body.get("authorization"))
        assertNull(body.get("assignedTo"))
    }

    @Test
    fun `list and detail log no client data`() {
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        root.addAppender(appender)
        try {
            val f = Firm()
            val submission = f.submission()
            f.get("/submissions")
            f.get("/submissions/$submission")
            f.get("/submissions?status=Jane%20Client")
        } finally {
            root.detachAppender(appender)
        }

        val text = appender.list.joinToString("\n") { "${it.formattedMessage} ${it.keyValuePairs.orEmpty()}" }
        listOf("Test Client", "client@example.test", "Jane").forEach { assertFalse(text.contains(it), text) }
    }

    private companion object {
        /** A questions snapshot as stored, in the order shown (not alphabetical). Serialized as the API returns it. */
        const val QUESTIONS =
            """[{"key":"othersInvolved","label":"Who else was involved?","section":"About the incident","kind":"textList"},""" +
                """{"key":"incidentDate","label":"When did it happen?","kind":"text"},""" +
                """{"key":"policeAttended","label":"Did the police come?","kind":"choice",""" +
                """"choices":[{"value":"yes","label":"Yes"},{"value":"no","label":"No"}]},""" +
                """{"key":"vehicles","label":"Each vehicle","kind":"group","fields":[{"key":"driver","label":"The driver"}]}]"""
    }
}
