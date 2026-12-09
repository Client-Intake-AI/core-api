package com.clientintake.coreapi.drafting

import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.db.jooq.enums.ConflictStatus
import com.clientintake.coreapi.db.jooq.enums.DraftStatus
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus.CERTIFIED
import com.clientintake.coreapi.db.jooq.tables.references.AUDIT_LOG
import com.clientintake.coreapi.db.jooq.tables.references.DRAFT
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.support.Fixtures
import com.clientintake.coreapi.support.TestPostgres
import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import org.jooq.DSLContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * `GET /drafts/:id/download` (PRI-31) over HTTP, with [FakeTokenVerifier] and a real database. The guard's own checks
 * are covered by `GatedEndpointGuardIntegrationTest`; this covers download's row of LLD §9.2, the certified-version
 * rule, the file itself, and the audit event of every download.
 */
@Tag("integration")
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DownloadIntegrationTest : TestPropertyProvider {
    private val database = TestPostgres.migratedDatabase()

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

    override fun getProperties(): Map<String, String> = database.properties()

    /** A firm with a signed-in lawyer and one submission in [status] whose only draft (version 1) is certified. */
    private inner class Scenario(
        status: SubmissionStatus = CERTIFIED,
    ) {
        val firm = fixtures.firm()
        val uid = UUID.randomUUID().toString()
        val lawyer = fixtures.lawyer(firm, uid)
        val submission = fixtures.submission(firm, status)
        val draft = fixtures.draft(submission, version = 1, status = DraftStatus.COMPLETED)

        init {
            dsl
                .update(SUBMISSION)
                .set(SUBMISSION.CONFLICT_STATUS, ConflictStatus.RESOLVED)
                .where(SUBMISSION.ID.eq(submission))
                .execute()
            fixtures.authorization(submission, lawyer)
            fixtures.certification(draft, lawyer)
        }

        fun request(
            id: UUID = draft,
            token: String = "valid-$uid",
        ): HttpRequest<Any> = HttpRequest.GET<Any>("/drafts/$id/download").bearerAuth(token)

        /** A download expected to succeed, with the file as bytes. */
        fun file(token: String = "valid-$uid"): HttpResponse<ByteArray> =
            client.toBlocking().exchange(request(token = token), ByteArray::class.java)

        fun downloadEvents() = auditLog.eventsFor(dsl, firm, AuditEntity.DRAFT, draft).filter { it.action == AuditAction.DRAFT_DOWNLOADED }

        fun eventCount() = dsl.fetchCount(AUDIT_LOG, AUDIT_LOG.FIRM_ID.eq(firm))
    }

    // Success

    @Test
    fun `a certified draft downloads as a DOCX whose text matches the stored body paragraph for paragraph`() {
        val s = Scenario()

        val response = s.file()

        assertEquals(200, response.code())
        assertEquals(DOCX_CONTENT_TYPE, response.contentType.get().toString())
        assertEquals("no-store", response.header(HttpHeaders.CACHE_CONTROL))
        val body = dsl.fetchValue(DRAFT.BODY, DRAFT.ID.eq(s.draft))!!
        val paragraphs = DocxXml.paragraphs(response.body()!!)
        assertEquals(DocxXml.normalizedLines(body), DocxXml.lines(paragraphs))
        assertEquals(CERTIFIED, dsl.fetchValue(SUBMISSION.STATUS, SUBMISSION.ID.eq(s.submission)))
    }

    @Test
    fun `the filename is built from the submission ID and version, never a client name`() {
        val s = Scenario()

        val disposition = s.file().header(HttpHeaders.CONTENT_DISPOSITION)!!

        assertEquals("attachment; filename=\"statement-of-claim-${s.submission}-v1.docx\"", disposition)
        listOf("Test Client", "Alex", "Example", "Sam", "Sample").forEach { assertFalse(disposition.contains(it), it) }
    }

    @Test
    fun `every download writes one draft_downloaded event with the draft ID and version`() {
        val s = Scenario()

        repeat(2) { assertEquals(200, s.file().code()) }

        val events = s.downloadEvents()
        assertEquals(2, events.size)
        assertEquals(2, s.eventCount())
        events.forEach { event ->
            assertEquals(s.draft, event.entityId)
            assertEquals(s.lawyer, event.actorId)
            val metadata = jsonMapper.readValue(event.metadata.data(), JsonNode::class.java)!!
            assertEquals(s.submission.toString(), metadata.get("submissionId")!!.stringValue)
            assertEquals(1, metadata.get("draftVersion")!!.intValue)
        }
    }

    // LLD §9.2: allowed only in certified

    // Certified version only

    // Auth, firms, decline
}
