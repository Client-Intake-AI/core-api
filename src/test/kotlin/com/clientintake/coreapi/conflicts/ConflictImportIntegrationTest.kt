package com.clientintake.coreapi.conflicts

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.db.jooq.tables.references.AUDIT_LOG
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_IMPORT
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_IMPORT_PREVIEW
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_RECORD
import com.clientintake.coreapi.db.jooq.tables.references.FIRM
import com.clientintake.coreapi.support.Fixtures
import com.clientintake.coreapi.support.ImportFixtures
import com.clientintake.coreapi.support.TestPostgres
import com.clientintake.coreapi.support.TestResponse
import com.clientintake.coreapi.support.send
import io.micronaut.core.type.Argument
import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpRequest
import io.micronaut.http.MediaType
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.http.client.multipart.MultipartBody
import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.slf4j.LoggerFactory
import java.time.OffsetDateTime
import java.util.UUID

/** GET /conflicts/template and POST /conflicts/import over HTTP, with [FakeTokenVerifier] and a real database. */
@Tag("integration")
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConflictImportIntegrationTest : TestPropertyProvider {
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

    override fun getProperties(): Map<String, String> =
        database.properties() + mapOf("conflict-import.max-file-size" to "$MAX_FILE_SIZE", "conflict-import.max-rows" to "$MAX_ROWS")

    private val valid = ImportFixtures.csv("valid.csv")

    /** A firm with a signed-in staff user. Each instance is an isolated tenant. */
    private inner class Firm(
        val id: UUID = fixtures.firm(),
    ) {
        val uid = UUID.randomUUID().toString()
        val user = fixtures.staff(id, uid)

        fun preview(
            bytes: ByteArray = valid,
            filename: String = "conflicts.csv",
        ) = import("mode=preview", bytes, filename)

        fun commit(
            token: String,
            bytes: ByteArray = valid,
            filename: String = "conflicts.csv",
        ) = import("mode=commit", bytes, filename, token)

        fun import(
            query: String,
            bytes: ByteArray?,
            filename: String = "conflicts.csv",
            token: String? = null,
        ): TestResponse {
            val body = MultipartBody.builder()
            if (bytes != null) body.addPart("file", filename, MediaType.APPLICATION_OCTET_STREAM_TYPE, bytes)
            if (token != null) body.addPart("previewToken", token)
            if (bytes == null && token == null) body.addPart("other", "x")
            return client.send(
                HttpRequest
                    .POST("/conflicts/import?$query", body.build())
                    .contentType(MediaType.MULTIPART_FORM_DATA_TYPE)
                    .bearerAuth("valid-$uid"),
            )
        }

        /** Previews [bytes] and returns the token. */
        fun previewToken(bytes: ByteArray = valid): String {
            val response = preview(bytes)
            assertEquals(200, response.status, response.body)
            return json(response).field("previewToken").stringValue
        }

        fun create(body: String): UUID {
            val response = client.send(HttpRequest.POST("/conflicts", body).bearerAuth("valid-$uid"))
            assertEquals(201, response.status, response.body)
            return UUID.fromString(json(response).field("id").stringValue)
        }

        fun delete(id: UUID) = assertEquals(204, client.send(HttpRequest.DELETE<Any>("/conflicts/$id").bearerAuth("valid-$uid")).status)

        fun listUpdatedAt(): OffsetDateTime? =
            dsl
                .select(FIRM.CONFLICT_LIST_UPDATED_AT)
                .from(FIRM)
                .where(FIRM.ID.eq(id))
                .fetchSingle()
                .value1()

        fun records() =
            dsl
                .selectFrom(CONFLICT_RECORD)
                .where(CONFLICT_RECORD.FIRM_ID.eq(id))
                .orderBy(CONFLICT_RECORD.ID)
                .fetch()

        fun record(id: UUID) = dsl.selectFrom(CONFLICT_RECORD).where(CONFLICT_RECORD.ID.eq(id)).fetchSingle()

        fun imports() =
            dsl
                .selectFrom(CONFLICT_IMPORT)
                .where(CONFLICT_IMPORT.FIRM_ID.eq(id))
                .orderBy(CONFLICT_IMPORT.CREATED_AT)
                .fetch()

        fun auditCount() = dsl.fetchCount(AUDIT_LOG, AUDIT_LOG.FIRM_ID.eq(id))

        /** The entries valid.csv matches: Northgate (an update: its notes differ) and Jane (unchanged). */
        fun seedValidMatches(): Pair<UUID, UUID> =
            create(
                """
                {"name":"Northgate Property Management Inc.","entityType":"organization","relationship":"adverse_party",
                 "fileNumber":"F-100","matterStatus":"open","dateOpened":"2024-01-15","responsibleLawyer":"A. Lawyer",
                 "aliases":["Northgate PM","NPM"],"notes":"Old note"}
                """,
            ) to
                create(
                    """
                    {"name":"Jane Q. Sample","entityType":"individual","relationship":"current_client","fileNumber":"12345",
                     "matterStatus":"closed","dateOpened":"2023-02-01","dateClosed":"2024-03-31","responsibleLawyer":"B. Counsel"}
                    """,
                )
    }

    private fun json(response: TestResponse): JsonNode = jsonMapper.readValue(response.body, JsonNode::class.java)!!

    private fun JsonNode.field(name: String): JsonNode = get(name) ?: throw AssertionError("No field $name in $this")

    private fun JsonNode.rows() = field("rows").values().toList()

    private fun JsonNode.outcomes() = rows().map { it.field("row").intValue to it.field("outcome").stringValue }

    private fun JsonNode.summary() =
        field("summary").let { s -> listOf("add", "update", "unchanged", "error").map { s.field(it).intValue } }

    private fun assertError(
        status: Int,
        code: String,
        response: TestResponse,
    ): JsonNode {
        assertEquals(status, response.status, response.body)
        val error = json(response).field("error")
        assertEquals(code, error.field("code").stringValue, response.body)
        return error
    }

    /** A list of `{ field, message }` as pairs. */
    private fun JsonNode.pairs() = values().map { it.field("field").stringValue to it.field("message").stringValue }

    private fun JsonNode.fieldErrors() = field("fields").pairs()

    // Template

    @Test
    fun `the template downloads as an xlsx that imports as one valid row`() {
        val firm = Firm()
        val response =
            client.toBlocking().exchange(
                HttpRequest.GET<Any>("/conflicts/template").bearerAuth("valid-${firm.uid}"),
                Argument.of(ByteArray::class.java),
            )

        assertEquals(200, response.code())
        assertEquals(XLSX_CONTENT_TYPE, response.contentType.get().toString())
        assertEquals("attachment; filename=\"$TEMPLATE_FILENAME\"", response.header(HttpHeaders.CONTENT_DISPOSITION))
        val file = parseImportFile(TEMPLATE_FILENAME, response.body()!!, MAX_ROWS)
        assertEquals(TEMPLATE_EXAMPLE, file.rows.single().cells)
    }

    @Test
    fun `both endpoints need a valid token`() {
        val body = MultipartBody.builder().addPart("file", "conflicts.csv", MediaType.TEXT_PLAIN_TYPE, valid).build()
        listOf(
            HttpRequest.GET<Any>("/conflicts/template"),
            HttpRequest.POST("/conflicts/import?mode=preview", body).contentType(MediaType.MULTIPART_FORM_DATA_TYPE),
        ).forEach { assertError(401, "UNAUTHENTICATED", client.send(it.bearerAuth("garbage"))) }
    }

    // Preview

    @Test
    fun `preview returns every row's outcome and writes nothing`() {
        val firm = Firm()
        val (northgate, jane) = firm.seedValidMatches()
        val before = Triple(firm.records(), firm.listUpdatedAt(), firm.auditCount())

        val response = firm.preview()

        assertEquals(200, response.status, response.body)
        val body = json(response)
        assertEquals(listOf(2 to "update", 3 to "unchanged", 4 to "add", 6 to "add"), body.outcomes())
        assertEquals(listOf(2, 1, 1, 0), body.summary())
        val (update, unchanged, add) = body.rows()
        assertEquals("Northgate Property Management Inc.", update.field("name").stringValue)
        assertEquals(northgate.toString(), update.field("recordId").stringValue)
        assertEquals(listOf("notes"), update.field("changedFields").values().map { it.stringValue })
        assertEquals(jane.toString(), unchanged.field("recordId").stringValue)
        assertNull(add.get("recordId"))
        assertNull(add.get("errors"))
        assertNotNull(UUID.fromString(body.field("previewToken").stringValue))
        assertTrue(OffsetDateTime.parse(body.field("expiresAt").stringValue).isAfter(OffsetDateTime.now()))
        assertNull(body.get("importId"))
        assertEquals(before, Triple(firm.records(), firm.listUpdatedAt(), firm.auditCount()))
        assertEquals(0, firm.imports().size)
    }

    @Test
    fun `csv and xlsx files give identical previews`() {
        val firm = Firm()
        firm.seedValidMatches()

        val csv = json(firm.preview(valid, "conflicts.csv"))
        val xlsx = json(firm.preview(ImportFixtures.xlsx(valid), "Conflicts.XLSX"))

        assertEquals(csv.field("rows"), xlsx.field("rows"))
        assertEquals(csv.field("summary"), xlsx.field("summary"))
    }

    @Test
    fun `row errors come back with a message per column`() {
        val body = json(Firm().preview(ImportFixtures.csv("row-errors.csv")))

        assertEquals(listOf(1, 0, 0, 7), body.summary())
        val missingName = body.rows().first()
        assertEquals("error", missingName.field("outcome").stringValue)
        assertEquals(listOf("Name" to "is required"), missingName.field("errors").pairs())
    }

    @Test
    fun `missing required columns fail the whole file with a clear message`() {
        val error = assertError(422, "INVALID_FILE", Firm().preview(ImportFixtures.csv("missing-columns.csv")))

        assertEquals("The file is missing required columns: Name, Relationship", error.field("message").stringValue)
        assertEquals(listOf("Name" to "is a required column", "Relationship" to "is a required column"), error.fieldErrors())
    }

    @Test
    fun `the request needs a mode, a file, and on commit a preview token`() {
        val firm = Firm()

        assertEquals(
            listOf("mode" to "must be preview or commit", "file" to "is required"),
            assertError(422, "VALIDATION_FAILED", firm.import("mode=upload", null)).fieldErrors(),
        )
        assertEquals(
            listOf("previewToken" to "is required to commit"),
            assertError(422, "VALIDATION_FAILED", firm.import("mode=commit", valid)).fieldErrors(),
        )
        assertEquals(
            listOf("previewToken" to "must be a previewToken returned by a preview"),
            assertError(422, "VALIDATION_FAILED", firm.commit("not-a-token")).fieldErrors(),
        )
    }

    @Test
    fun `files over the size or row limit are refused`() {
        val firm = Firm()
        val rows = (1..MAX_ROWS + 1).joinToString("\n") { "Person $it,Adverse party" }

        assertError(413, "REQUEST_ENTITY_TOO_LARGE", firm.preview(ByteArray(MAX_FILE_SIZE + 1) { 'a'.code.toByte() }))
        assertError(422, "INVALID_FILE", firm.preview("Name,Relationship\n$rows\n".toByteArray()))
    }

    // Commit

    @Test
    fun `commit applies exactly what the preview showed, with one import record and one audit event`() {
        val firm = Firm()
        val (northgate, jane) = firm.seedValidMatches()
        val unlisted = firm.create("""{"name":"Unlisted Party","relationship":"related_party"}""")
        val deleted = firm.create("""{"name":"Pat Example","relationship":"former_client","fileNumber":"F-200"}""")
        firm.delete(deleted)
        val janeBefore = firm.record(jane)
        val preview = json(firm.preview())
        val listBefore = firm.listUpdatedAt()

        val response = firm.commit(preview.field("previewToken").stringValue)

        assertEquals(200, response.status, response.body)
        val body = json(response)
        assertEquals(preview.outcomes(), body.outcomes())
        assertEquals(preview.summary(), body.summary())
        val importId = UUID.fromString(body.field("importId").stringValue)
        // The commit's rows are the preview's, with the added entries' IDs.
        preview.rows().zip(body.rows()).forEach { (previewed, applied) ->
            if (previewed.field("outcome").stringValue != "add") assertEquals(previewed, applied)
        }
        val added =
            body
                .rows()
                .filter {
                    it
                        .field(
                            "outcome",
                        ).stringValue == "add"
                }.map { UUID.fromString(it.field("recordId").stringValue) }

        val import = firm.imports().single()
        assertEquals(importId, import.id)
        assertEquals(listOf(2, 1, 0), listOf(import.rowsAdded, import.rowsUpdated, import.rowsFailed))
        assertEquals("conflicts.csv", import.filename)
        assertEquals(firm.user, import.uploadedBy)

        val updated = firm.record(northgate)
        assertEquals("Landlord", updated.notes)
        assertEquals(importId, updated.importId)
        assertEquals(firm.user, updated.updatedBy)
        assertEquals(janeBefore, firm.record(jane))
        val riverside = firm.record(added[0])
        assertEquals("Riverside Holdings, Ltd.", riverside.name)
        assertEquals(listOf("Riverside", "RH Group"), riverside.aliases!!.toList())
        assertEquals(importId, riverside.importId)
        assertEquals(firm.user, riverside.createdBy)
        // No entry is deleted, and a deleted one stays deleted; its row adds a new entry.
        assertNull(firm.record(unlisted).deletedAt)
        assertNotNull(firm.record(deleted).deletedAt)
        assertNotEquals(deleted, added[1])
        assertEquals(6, firm.records().size)

        val events = auditLog.eventsFor(dsl, firm.id, AuditEntity.CONFLICT_IMPORT, importId)
        assertEquals(AuditAction.CONFLICT_IMPORT_COMMITTED, events.single().action)
        assertEquals(
            mapOf("rowsAdded" to 2, "rowsUpdated" to 1, "rowsFailed" to 0),
            jsonMapper.readValue(events.single().metadata.data(), Map::class.java),
        )
        assertEquals(1, dsl.fetchCount(AUDIT_LOG, AUDIT_LOG.FIRM_ID.eq(firm.id), AUDIT_LOG.ENTITY.eq(AuditEntity.CONFLICT_IMPORT.value)))
        assertTrue(firm.listUpdatedAt()!! > listBefore!!)
    }

    @Test
    fun `rows with errors are skipped on commit and counted as failed`() {
        val firm = Firm()
        val file = ImportFixtures.csv("row-errors.csv")

        val body = json(firm.commit(firm.previewToken(file), file))

        assertEquals(listOf(1, 0, 0, 7), body.summary())
        val import = firm.imports().single()
        assertEquals(listOf(1, 0, 7), listOf(import.rowsAdded, import.rowsUpdated, import.rowsFailed))
        assertEquals(listOf("Sam Sample"), firm.records().map { it.name })
    }

    @Test
    fun `re-importing the same file leaves everything unchanged`() {
        val firm = Firm()
        firm.commit(firm.previewToken())
        val records = firm.records()
        val listUpdatedAt = firm.listUpdatedAt()

        val preview = json(firm.preview())
        val commit = json(firm.commit(preview.field("previewToken").stringValue))

        assertEquals(List(4) { "unchanged" }, preview.outcomes().map { it.second })
        assertEquals(List(4) { "unchanged" }, commit.outcomes().map { it.second })
        assertEquals(records, firm.records())
        // A commit that changes nothing doesn't mark checks as "re-check needed", but is still recorded.
        assertEquals(listUpdatedAt, firm.listUpdatedAt())
        assertEquals(listOf(0, 0, 0), firm.imports().last().let { listOf(it.rowsAdded, it.rowsUpdated, it.rowsFailed) })
    }

    @Test
    fun `a reused preview token is refused`() {
        val firm = Firm()
        val token = firm.previewToken()
        assertEquals(200, firm.commit(token).status)

        assertError(409, "PREVIEW_USED", firm.commit(token))
        assertEquals(1, firm.imports().size)
    }

    @Test
    fun `an expired preview token is refused`() {
        val firm = Firm()
        val token = firm.previewToken()
        dsl
            .update(CONFLICT_IMPORT_PREVIEW)
            .set(CONFLICT_IMPORT_PREVIEW.EXPIRES_AT, DSL.currentOffsetDateTime())
            .where(CONFLICT_IMPORT_PREVIEW.ID.eq(UUID.fromString(token)))
            .execute()

        assertError(409, "PREVIEW_EXPIRED", firm.commit(token))
        assertEquals(0, firm.records().size)
    }

    @Test
    fun `a commit after the list changed is refused until previewed again`() {
        val firm = Firm()
        val token = firm.previewToken()
        firm.create("""{"name":"Someone Else","relationship":"adverse_party"}""")

        assertError(409, "LIST_CHANGED", firm.commit(token))
        assertEquals(1, firm.records().size)
        assertEquals(0, firm.imports().size)
        assertEquals(200, firm.commit(firm.previewToken()).status)
    }

    @Test
    fun `a commit must send the previewed file`() {
        val firm = Firm()
        val token = firm.previewToken()

        val error = assertError(422, "VALIDATION_FAILED", firm.commit(token, ImportFixtures.csv("row-errors.csv")))

        assertEquals(listOf("file" to "must be the file that was previewed"), error.fieldErrors())
        assertEquals(200, firm.commit(token).status)
    }

    @Test
    fun `only the user who previewed can commit, and only in their firm`() {
        val firm = Firm()
        val token = firm.previewToken()

        assertError(403, "FORBIDDEN", Firm().commit(token))
        assertError(403, "FORBIDDEN", Firm(firm.id).commit(token))
        assertError(404, "NOT_FOUND", firm.commit(UUID.randomUUID().toString()))
        assertEquals(200, firm.commit(token).status)
    }

    @Test
    fun `no entry names reach the logs or the audit log`() {
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        root.addAppender(appender)
        try {
            val firm = Firm()
            firm.commit(firm.previewToken())
            firm.preview(ImportFixtures.csv("row-errors.csv"))

            val logged = appender.list.joinToString("\n") { "${it.formattedMessage} ${it.keyValuePairs}" }
            listOf("Northgate", "Riverside", "Sample", "Example").forEach { assertFalse(logged.contains(it), logged) }
            val audit =
                dsl
                    .select(AUDIT_LOG.METADATA)
                    .from(AUDIT_LOG)
                    .where(AUDIT_LOG.FIRM_ID.eq(firm.id))
                    .fetch { it.value1()!!.data() }
            assertFalse(audit.joinToString().contains("Northgate"))
        } finally {
            root.detachAppender(appender)
        }
    }

    companion object {
        private const val MAX_FILE_SIZE = 20_000
        private const val MAX_ROWS = 50
    }
}
