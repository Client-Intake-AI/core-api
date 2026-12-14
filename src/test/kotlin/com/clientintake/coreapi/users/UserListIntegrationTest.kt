package com.clientintake.coreapi.users

import com.clientintake.coreapi.db.jooq.enums.UserStatus
import com.clientintake.coreapi.db.jooq.tables.references.APP_USER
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
import org.jooq.impl.DSL
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID

/** GET /users over HTTP, with [FakeTokenVerifier] and a real database. */
@Tag("integration")
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UserListIntegrationTest : TestPropertyProvider {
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

    /** A firm with a signed-in staff user named "Signed In". Each instance is an isolated tenant. */
    private inner class Firm {
        val id = fixtures.firm()
        val uid = UUID.randomUUID().toString()
        val me = fixtures.staff(id, uid, name = "Signed In")

        fun get(query: String = "") = client.send(HttpRequest.GET<Any>("/users?$query").bearerAuth("valid-$uid"))

        /** The users on one page, in order, and its next cursor. */
        fun page(query: String = ""): Pair<List<JsonNode>, String?> {
            val response = get(query)
            assertEquals(200, response.status, response.body)
            val json = json(response)
            return json.get("items")!!.values().toList() to json.get("nextCursor")?.stringValue
        }

        fun names(query: String = "") = page(query).first.map { it.get("name")!!.stringValue }

        fun disable(user: UUID) {
            dsl
                .update(APP_USER)
                .set(APP_USER.DISABLED_AT, DSL.currentOffsetDateTime())
                .where(APP_USER.ID.eq(user))
                .execute()
        }
    }

    private fun json(response: TestResponse): JsonNode = jsonMapper.readValue(response.body, JsonNode::class.java)!!

    private fun assertError(
        status: Int,
        code: String,
        response: TestResponse,
    ) {
        assertEquals(status, response.status, response.body)
        assertEquals(code, json(response).get("error")!!.get("code")!!.stringValue, response.body)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "expired", "garbage"])
    fun `needs a valid token`(token: String) {
        val request = HttpRequest.GET<Any>("/users")
        if (token.isNotEmpty()) request.bearerAuth(token)

        assertError(401, "UNAUTHENTICATED", client.send(request))
    }

    @Test
    fun `returns only the firm's users, by name, with id, name, and role only`() {
        val firm = Firm()
        val lawyer = fixtures.lawyer(firm.id, name = "Bea Lawyer")
        fixtures.staff(firm.id, name = "alex staff")
        val other = Firm()
        fixtures.lawyer(other.id, name = "Aaron Elsewhere")

        val (items, next) = firm.page()

        assertEquals(listOf("alex staff", "Bea Lawyer", "Signed In"), items.map { it.get("name")!!.stringValue })
        val bea = items[1]
        assertEquals(setOf("id", "name", "role"), bea.entries().map { it.key }.toSet())
        assertEquals(lawyer.toString(), bea.get("id")!!.stringValue)
        assertEquals("lawyer", bea.get("role")!!.stringValue)
        assertEquals("staff", items[0].get("role")!!.stringValue)
        assertNull(next)
    }

    @Test
    fun `a disabled user doesn't appear`() {
        val firm = Firm()
        firm.disable(fixtures.lawyer(firm.id, name = "Gone Lawyer"))
        fixtures.staff(firm.id, name = "Here Staff")

        assertEquals(listOf("Here Staff", "Signed In"), firm.names())
    }

    @Test
    fun `pending and rejected users don't appear and can't be assigned`() {
        val firm = Firm()
        val signUps =
            listOf(UserStatus.PENDING, UserStatus.REJECTED).map { fixtures.registeredUser(firm.id, it, name = "Signed Up $it") }

        assertEquals(listOf("Signed In"), firm.names())
        signUps.forEach { userId ->
            val submission = fixtures.submission(firm.id)
            val response =
                client.send(
                    HttpRequest.POST("/submissions/$submission/assign", """{"userId":"$userId"}""").bearerAuth("valid-${firm.uid}"),
                )
            assertError(422, "VALIDATION_FAILED", response)
        }
    }

    @Test
    fun `users with the same name are ordered by ID`() {
        val firm = Firm()
        val ids = List(3) { fixtures.staff(firm.id, name = "Same Name") }

        val listed =
            firm
                .page()
                .first
                .filter { it.get("name")!!.stringValue == "Same Name" }
                .map { it.get("id")!!.stringValue }

        // Postgres orders UUIDs bytewise, as their lower-case text sorts (java.util.UUID.compareTo is signed).
        assertEquals(ids.map { it.toString() }.sorted(), listed)
    }

    @Test
    fun `pages run by name, case-insensitive, with no gaps or repeats`() {
        val firm = Firm()
        listOf("delta", "Alpha", "charlie", "Bravo", "echo").forEach { fixtures.staff(firm.id, name = it) }

        val (first, cursor1) = firm.page("limit=2")
        val (second, cursor2) = firm.page("limit=2&cursor=$cursor1")
        val (third, cursor3) = firm.page("limit=2&cursor=$cursor2")

        fun List<JsonNode>.names() = map { it.get("name")!!.stringValue }
        assertEquals(listOf("Alpha", "Bravo"), first.names())
        assertEquals(listOf("charlie", "delta"), second.names())
        assertEquals(listOf("echo", "Signed In"), third.names())
        assertNull(cursor3)
        assertFalse(cursor1!!.contains("Bravo"))
    }

    @Test
    fun `a page continues after a cursor user who was disabled in between`() {
        val firm = Firm()
        val alpha = fixtures.staff(firm.id, name = "Alpha")
        fixtures.staff(firm.id, name = "Bravo")

        val cursor = firm.page("limit=1").second
        firm.disable(alpha)

        assertEquals(listOf("Bravo", "Signed In"), firm.names("cursor=$cursor"))
    }

    @Test
    fun `another firm's cursor gives an empty page`() {
        val theirs = Firm()
        fixtures.staff(theirs.id, name = "A")
        val cursor = theirs.page("limit=1").second

        assertEquals(emptyList<String>(), Firm().names("cursor=$cursor"))
    }

    @Test
    fun `invalid parameters return 422 per parameter`() {
        val response = Firm().get("limit=0&cursor=not-a-cursor")

        assertError(422, "VALIDATION_FAILED", response)
        val fields =
            json(response)
                .get("error")!!
                .get("fields")!!
                .values()
                .map { it.get("field")!!.stringValue }
        assertEquals(listOf("limit", "cursor"), fields)
    }

    @Test
    fun `every user listed is accepted by assign`() {
        val firm = Firm()
        fixtures.lawyer(firm.id, name = "Lawyer One")
        fixtures.staff(firm.id, name = "Staff One")
        firm.disable(fixtures.staff(firm.id, name = "Disabled Staff"))

        val listed = firm.page().first.map { it.get("id")!!.stringValue }

        assertEquals(3, listed.size)
        listed.forEach { userId ->
            val submission = fixtures.submission(firm.id)
            val response =
                client.send(
                    HttpRequest.POST("/submissions/$submission/assign", """{"userId":"$userId"}""").bearerAuth("valid-${firm.uid}"),
                )
            assertEquals(200, response.status, response.body)
        }
    }
}
