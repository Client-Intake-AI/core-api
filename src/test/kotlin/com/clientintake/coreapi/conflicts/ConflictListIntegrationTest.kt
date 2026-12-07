package com.clientintake.coreapi.conflicts

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.db.jooq.tables.references.AUDIT_LOG
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_RECORD
import com.clientintake.coreapi.db.jooq.tables.references.FIRM
import com.clientintake.coreapi.db.migrate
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
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.LoggerFactory
import java.time.OffsetDateTime
import java.util.UUID

/** GET, POST /conflicts and PATCH, DELETE /conflicts/:id over HTTP, with [FakeTokenVerifier] and a real database. */
@Tag("integration")
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConflictListIntegrationTest : TestPropertyProvider {
    private val postgres = postgresContainer()

    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    @Inject
    lateinit var dsl: DSLContext

    @Inject
    lateinit var auditLog: AuditLog

    @Inject
    lateinit var conflictList: ConflictList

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

    /** A firm with a signed-in staff user. Each instance is an isolated tenant. */
    private inner class Firm {
        val id = fixtures.firm()
        val uid = UUID.randomUUID().toString()
        val user = fixtures.staff(id, uid)

        fun get(query: String = "") = client.send(HttpRequest.GET<Any>("/conflicts?$query").bearerAuth("valid-$uid"))

        fun create(body: String) = client.send(HttpRequest.POST("/conflicts", body).bearerAuth("valid-$uid"))

        fun patch(
            id: UUID,
            body: String,
        ) = client.send(HttpRequest.PATCH("/conflicts/$id", body).bearerAuth("valid-$uid"))

        fun delete(id: UUID) = client.send(HttpRequest.DELETE<Any>("/conflicts/$id").bearerAuth("valid-$uid"))

        /** Creates an entry and returns its ID. */
        fun entry(
            name: String,
            relationship: String = "adverse_party",
            extra: String = "",
        ): UUID {
            val response = create("""{"name":"$name","relationship":"$relationship"$extra}""")
            assertEquals(201, response.status, response.body)
            return UUID.fromString(json(response).field("id").stringValue)
        }

        /** The names on one page, in order, and its next cursor. */
        fun page(query: String = ""): Pair<List<String>, String?> {
            val response = get(query)
            assertEquals(200, response.status, response.body)
            val json = json(response)
            return json.field("items").values().map { it.field("name").stringValue } to json.get("nextCursor")?.stringValue
        }

        fun names(query: String = "") = page(query).first

        fun listUpdatedAt(): OffsetDateTime? =
            dsl
                .select(FIRM.CONFLICT_LIST_UPDATED_AT)
                .from(FIRM)
                .where(FIRM.ID.eq(id))
                .fetchSingle()
                .value1()

        fun events(entry: UUID) = auditLog.eventsFor(dsl, id, AuditEntity.CONFLICT_RECORD, entry)
    }

    private fun json(response: TestResponse): JsonNode = jsonMapper.readValue(response.body, JsonNode::class.java)!!

    private fun JsonNode.field(name: String): JsonNode = get(name) ?: throw AssertionError("No field $name in $this")

    private fun JsonNode.keys(): Set<String> = entries().map { it.key }.toSet()

    private fun assertError(
        status: Int,
        code: String,
        response: TestResponse,
    ) {
        assertEquals(status, response.status, response.body)
        assertEquals(code, json(response).field("error").field("code").stringValue, response.body)
    }

    private fun changedFields(event: com.clientintake.coreapi.audit.AuditEvent): List<String> =
        jsonMapper
            .readValue(event.metadata.data(), JsonNode::class.java)!!
            .get("changedFields")
            ?.values()
            ?.map { it.stringValue }
            .orEmpty()

    // 401

    @ParameterizedTest
    @ValueSource(strings = ["", "expired", "garbage"])
    fun `every endpoint needs a valid token`(token: String) {
        val firm = Firm()
        val entry = firm.entry("Jane Doe")
        listOf(
            HttpRequest.GET<Any>("/conflicts"),
            HttpRequest.POST("/conflicts", """{"name":"X","relationship":"adverse_party"}"""),
            HttpRequest.PATCH("/conflicts/$entry", "{}"),
            HttpRequest.DELETE<Any>("/conflicts/$entry"),
        ).forEach { request ->
            if (token.isNotEmpty()) request.bearerAuth(token)
            assertError(401, "UNAUTHENTICATED", client.send(request))
        }
    }

    // Create

    @Test
    fun `create stores the entry with its normalized name and returns it`() {
        val firm = Firm()

        val response =
            firm.create(
                """
                {"name":"Northgate Property Management Inc.","entityType":"organization","relationship":"adverse_party",
                 "fileNumber":"F-100","matterStatus":"open","dateOpened":"2024-01-15","responsibleLawyer":"A. Lawyer",
                 "aliases":["Northgate PM"],"notes":"Landlord"}
                """,
            )

        assertEquals(201, response.status, response.body)
        val body = json(response)
        val id = UUID.fromString(body.field("id").stringValue)
        assertEquals("Northgate Property Management Inc.", body.field("name").stringValue)
        assertEquals("organization", body.field("entityType").stringValue)
        assertEquals("adverse_party", body.field("relationship").stringValue)
        assertEquals("2024-01-15", body.field("dateOpened").stringValue)
        assertEquals(listOf("Northgate PM"), body.field("aliases").values().map { it.stringValue })
        assertEquals(firm.user.toString(), body.field("createdBy").stringValue)
        assertFalse(body.keys().contains("deletedAt"))
        assertEquals(
            "northgate property management",
            dsl
                .select(CONFLICT_RECORD.NORMALIZED_NAME)
                .from(CONFLICT_RECORD)
                .where(CONFLICT_RECORD.ID.eq(id))
                .fetchOne()
                ?.value1(),
        )
    }

    @Test
    fun `an entry without aliases returns an empty list`() {
        val response = Firm().create("""{"name":"Jane Doe","relationship":"former_client"}""")

        assertEquals(201, response.status, response.body)
        assertEquals(0, json(response).field("aliases").size())
    }

    @Test
    fun `create writes one audit event with the set field names and bumps the list's update time`() {
        val firm = Firm()
        assertNull(firm.listUpdatedAt())

        val id = firm.entry("Jane Doe", extra = ""","fileNumber":"F-1","aliases":["Janie"]""")

        val event = firm.events(id).single()
        assertEquals(AuditAction.CONFLICT_RECORD_CREATED, event.action)
        assertEquals(firm.user, event.actorId)
        assertEquals(listOf("name", "relationship", "fileNumber", "aliases"), changedFields(event))
        assertFalse(event.metadata.data().contains("Jane"), event.metadata.data())
        assertNotNull(firm.listUpdatedAt())
    }

    @Test
    fun `invalid fields return 422 with an error per field and write nothing`() {
        val firm = Firm()

        val response = firm.create("""{"relationship":"client","dateOpened":"2024-02-02","dateClosed":"2024-02-01","aliases":"x"}""")

        assertError(422, "VALIDATION_FAILED", response)
        assertEquals(
            listOf("aliases", "dateClosed", "name", "relationship"),
            json(response)
                .field("error")
                .field("fields")
                .values()
                .map { it.field("field").stringValue },
        )
        assertEquals(0, dsl.fetchCount(CONFLICT_RECORD, CONFLICT_RECORD.FIRM_ID.eq(firm.id)))
        assertNull(firm.listUpdatedAt())
    }

    @Test
    fun `malformed JSON is 400`() {
        assertEquals(400, Firm().create("""{"name":""").status)
    }

    @Test
    fun `a duplicate active entry returns 409`() {
        val firm = Firm()
        firm.entry("Jane Doe", extra = ""","fileNumber":"F-1"""")

        // Same normalized name, relationship, and file number.
        val response = firm.create("""{"name":"JANE  DOE","relationship":"adverse_party","fileNumber":"F-1"}""")

        assertError(409, "DUPLICATE_ENTRY", response)
        assertFalse(response.body.contains("JANE"), response.body)
    }

    @Test
    fun `entries without a file number are duplicates of each other`() {
        val firm = Firm()
        firm.entry("Jane Doe")

        assertError(409, "DUPLICATE_ENTRY", firm.create("""{"name":"Jane Doe","relationship":"adverse_party"}"""))
    }

    @Test
    fun `a different relationship or file number is not a duplicate`() {
        val firm = Firm()
        firm.entry("Jane Doe")

        firm.entry("Jane Doe", relationship = "former_client")
        firm.entry("Jane Doe", extra = ""","fileNumber":"F-2"""")
    }

    @Test
    fun `the same entry in another firm is not a duplicate`() {
        Firm().entry("Jane Doe")
        Firm().entry("Jane Doe")
    }

    @Test
    fun `any firm user can edit the list for now`() {
        val firm = Firm()
        val lawyerUid = UUID.randomUUID().toString()
        fixtures.lawyer(firm.id, lawyerUid)

        val byLawyer =
            client.send(
                HttpRequest.POST("/conflicts", """{"name":"A","relationship":"adverse_party"}""").bearerAuth("valid-$lawyerUid"),
            )

        assertEquals(201, byLawyer.status, byLawyer.body)
        firm.entry("B") // staff
    }

    // Edit

    @Test
    fun `patch changes only the fields sent, records their names, and bumps the update time`() {
        val firm = Firm()
        val id = firm.entry("Jane Doe", extra = ""","fileNumber":"F-1","notes":"keep"""")
        val createdAt = firm.listUpdatedAt()!!

        val response = firm.patch(id, """{"name":"Jane A. Doe","fileNumber":null,"matterStatus":"closed"}""")

        assertEquals(200, response.status, response.body)
        val body = json(response)
        assertEquals("Jane A. Doe", body.field("name").stringValue)
        assertEquals("closed", body.field("matterStatus").stringValue)
        assertEquals("keep", body.field("notes").stringValue)
        assertFalse(body.keys().contains("fileNumber"))
        assertEquals(firm.user.toString(), body.field("updatedBy").stringValue)
        assertEquals(
            "jane a doe",
            dsl
                .select(CONFLICT_RECORD.NORMALIZED_NAME)
                .from(CONFLICT_RECORD)
                .where(CONFLICT_RECORD.ID.eq(id))
                .fetchOne()
                ?.value1(),
        )
        val events = firm.events(id)
        assertEquals(listOf(AuditAction.CONFLICT_RECORD_CREATED, AuditAction.CONFLICT_RECORD_UPDATED), events.map { it.action })
        assertEquals(listOf("name", "fileNumber", "matterStatus"), changedFields(events.last()))
        assertTrue(firm.listUpdatedAt()!! > createdAt)
    }

    @Test
    fun `a patch that changes nothing writes no event and keeps the update time`() {
        val firm = Firm()
        val id = firm.entry("Jane Doe")
        val before = firm.listUpdatedAt()

        val response = firm.patch(id, """{"name":"  Jane Doe "}""")

        assertEquals(200, response.status, response.body)
        assertEquals(1, firm.events(id).size)
        assertEquals(before, firm.listUpdatedAt())
    }

    @Test
    fun `an invalid patch returns 422 and leaves the entry unchanged`() {
        val firm = Firm()
        val id = firm.entry("Jane Doe", extra = ""","dateOpened":"2024-03-01"""")

        val response = firm.patch(id, """{"dateClosed":"2024-02-01","name":null}""")

        assertError(422, "VALIDATION_FAILED", response)
        assertEquals(
            listOf("dateClosed", "name"),
            json(response)
                .field("error")
                .field("fields")
                .values()
                .map { it.field("field").stringValue },
        )
        assertEquals(1, firm.events(id).size)
    }

    @Test
    fun `a patch that makes an entry a duplicate returns 409`() {
        val firm = Firm()
        firm.entry("Jane Doe")
        val other = firm.entry("John Roe")

        assertError(409, "DUPLICATE_ENTRY", firm.patch(other, """{"name":"Jane Doe"}"""))
        assertEquals(1, firm.events(other).size)
    }

    @Test
    fun `a deleted entry can't be edited`() {
        val firm = Firm()
        val id = firm.entry("Jane Doe")
        firm.delete(id)

        assertError(409, "INVALID_STATE", firm.patch(id, """{"notes":"x"}"""))
    }

    // Delete

    @Test
    fun `delete sets deleted_at, hides the entry from the list and from checks, and is audited once`() {
        val firm = Firm()
        val id = firm.entry("Jane Doe")
        val kept = firm.entry("John Roe")
        val createdAt = firm.listUpdatedAt()!!

        val response = firm.delete(id)

        assertEquals(204, response.status, response.body)
        assertNotNull(
            dsl
                .select(CONFLICT_RECORD.DELETED_AT)
                .from(CONFLICT_RECORD)
                .where(CONFLICT_RECORD.ID.eq(id))
                .fetchOne()
                ?.value1(),
        )
        assertEquals(listOf("John Roe"), firm.names())
        assertEquals(listOf(kept), conflictList.activeCandidates(dsl, firm.id).map { it.id })
        assertEquals(AuditAction.CONFLICT_RECORD_DELETED, firm.events(id).last().action)
        assertTrue(firm.listUpdatedAt()!! > createdAt)
    }

    @Test
    fun `a second delete is a no-op`() {
        val firm = Firm()
        val id = firm.entry("Jane Doe")
        firm.delete(id)
        val deletedAt =
            dsl
                .select(CONFLICT_RECORD.DELETED_AT)
                .from(CONFLICT_RECORD)
                .where(CONFLICT_RECORD.ID.eq(id))
                .fetchOne()
                ?.value1()
        val updatedAt = firm.listUpdatedAt()

        val response = firm.delete(id)

        assertEquals(204, response.status, response.body)
        assertEquals(
            deletedAt,
            dsl
                .select(CONFLICT_RECORD.DELETED_AT)
                .from(CONFLICT_RECORD)
                .where(CONFLICT_RECORD.ID.eq(id))
                .fetchOne()
                ?.value1(),
        )
        assertEquals(1, firm.events(id).count { it.action == AuditAction.CONFLICT_RECORD_DELETED })
        assertEquals(updatedAt, firm.listUpdatedAt())
    }

    @Test
    fun `deleted entries are listed only when asked for`() {
        val firm = Firm()
        val id = firm.entry("Jane Doe")
        firm.delete(id)

        assertEquals(emptyList<String>(), firm.names())
        val all = json(firm.get("includeDeleted=true")).field("items").values().single()
        assertEquals(id.toString(), all.field("id").stringValue)
        assertTrue(all.keys().contains("deletedAt"))
    }

    @Test
    fun `an entry can be added again after the old one is deleted`() {
        val firm = Firm()
        firm.delete(firm.entry("Jane Doe"))

        firm.entry("Jane Doe")
    }

    // Firm scoping

    @Test
    fun `another firm's entry is 403 on edit and delete, and never listed`() {
        val mine = Firm()
        val theirs = Firm()
        val id = theirs.entry("Jane Doe")

        assertError(403, "FORBIDDEN", mine.patch(id, """{"notes":"x"}"""))
        assertError(403, "FORBIDDEN", mine.delete(id))
        assertEquals(emptyList<String>(), mine.names("includeDeleted=true"))
        assertNull(
            dsl
                .select(CONFLICT_RECORD.DELETED_AT)
                .from(CONFLICT_RECORD)
                .where(CONFLICT_RECORD.ID.eq(id))
                .fetchOne()
                ?.value1(),
        )
        assertEquals(1, theirs.events(id).size)
        assertNull(mine.listUpdatedAt())
    }

    @Test
    fun `an unknown entry is 404`() {
        val firm = Firm()
        assertError(404, "NOT_FOUND", firm.patch(UUID.randomUUID(), """{"notes":"x"}"""))
        assertError(404, "NOT_FOUND", firm.delete(UUID.randomUUID()))
    }

    // List

    @Test
    fun `search matches part of a name or an alias, ignoring case and accents`() {
        val firm = Firm()
        firm.entry("René Tremblay")
        firm.entry("Crestline Insurance Company", extra = ""","aliases":["Crest Mutual"]""")
        firm.entry("Northgate Property Management Inc.", extra = ""","aliases":["NPM Holdings"]""")
        firm.entry("100% Pure Ltd")

        assertEquals(listOf("Crestline Insurance Company"), firm.names("q=crest"))
        assertEquals(listOf("Crestline Insurance Company"), firm.names("q=MUTUAL"))
        assertEquals(listOf("Northgate Property Management Inc."), firm.names("q=npm%20hold"))
        assertEquals(listOf("René Tremblay"), firm.names("q=rene"))
        // LIKE wildcards in the term match literally.
        assertEquals(listOf("100% Pure Ltd"), firm.names("q=%25"))
        assertEquals(emptyList<String>(), firm.names("q=_"))
    }

    @Test
    fun `filters by relationship and matter status combine`() {
        val firm = Firm()
        firm.entry("A Open Adverse", extra = ""","matterStatus":"open"""")
        firm.entry("B Closed Adverse", extra = ""","matterStatus":"closed"""")
        firm.entry("C Open Former", relationship = "former_client", extra = ""","matterStatus":"open"""")

        assertEquals(listOf("A Open Adverse", "B Closed Adverse"), firm.names("relationship=adverse_party"))
        assertEquals(listOf("A Open Adverse", "C Open Former"), firm.names("matterStatus=open"))
        assertEquals(listOf("C Open Former"), firm.names("relationship=former_client&matterStatus=open"))
    }

    @Test
    fun `pages run by name, case-insensitive, with no gaps or repeats`() {
        val firm = Firm()
        listOf("delta", "Alpha", "charlie", "Bravo", "echo").forEach { firm.entry(it) }

        val (first, cursor1) = firm.page("limit=2")
        val (second, cursor2) = firm.page("limit=2&cursor=$cursor1")
        val (third, cursor3) = firm.page("limit=2&cursor=$cursor2")

        assertEquals(listOf("Alpha", "Bravo"), first)
        assertEquals(listOf("charlie", "delta"), second)
        assertEquals(listOf("echo"), third)
        assertNull(cursor3)
        assertFalse(cursor1!!.contains("Bravo"))
    }

    @Test
    fun `another firm's cursor gives an empty page`() {
        val theirs = Firm()
        listOf("a", "b").forEach { theirs.entry(it) }
        val cursor = theirs.page("limit=1").second
        val mine = Firm()
        mine.entry("z")

        assertEquals(emptyList<String>(), mine.names("cursor=$cursor"))
    }

    @Test
    fun `invalid parameters return 422 per parameter`() {
        val response = Firm().get("relationship=client&limit=500")

        assertError(422, "VALIDATION_FAILED", response)
        assertEquals(
            listOf("relationship", "limit"),
            json(response)
                .field("error")
                .field("fields")
                .values()
                .map { it.field("field").stringValue },
        )
    }

    // Logging

    @Test
    fun `no entry names, aliases, or search terms reach the logs or the audit log`() {
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        root.addAppender(appender)
        try {
            val firm = Firm()
            val id = firm.entry("Zebulon Secretname", extra = ""","aliases":["Zeb Hidden"]""")
            firm.patch(id, """{"notes":"Zebulon private note"}""")
            firm.create("""{"name":"Zebulon Secretname","relationship":"adverse_party"}""")
            firm.get("q=Zebulon")
            firm.delete(id)

            val logged = appender.list.joinToString("\n") { "${it.formattedMessage} ${it.keyValuePairs}" }
            assertFalse(logged.contains("Zeb"), logged)
            val audit =
                dsl
                    .select(AUDIT_LOG.METADATA)
                    .from(AUDIT_LOG)
                    .where(AUDIT_LOG.FIRM_ID.eq(firm.id))
                    .fetch { it.value1()!!.data() }
            assertFalse(audit.any { it.contains("Zeb") }, audit.toString())
        } finally {
            root.detachAppender(appender)
        }
    }
}
