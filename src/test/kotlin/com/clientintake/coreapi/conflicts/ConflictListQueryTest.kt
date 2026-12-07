package com.clientintake.coreapi.conflicts

import com.clientintake.coreapi.db.jooq.enums.ConflictMatterStatus
import com.clientintake.coreapi.db.jooq.enums.ConflictRelationship
import com.clientintake.coreapi.error.ApiException
import com.clientintake.coreapi.submission.DEFAULT_PAGE_SIZE
import io.micronaut.http.HttpStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID

class ConflictListQueryTest {
    private fun parse(
        q: String? = null,
        relationship: String? = null,
        matterStatus: String? = null,
        includeDeleted: String? = null,
        limit: String? = null,
        cursor: String? = null,
    ) = ConflictListQuery.parse(q, relationship, matterStatus, includeDeleted, limit, cursor)

    @Test
    fun `no parameters means active entries only and the default page size`() {
        assertEquals(ConflictListQuery(limit = DEFAULT_PAGE_SIZE, includeDeleted = false), parse())
    }

    @Test
    fun `valid parameters are parsed`() {
        val id = UUID.randomUUID()
        assertEquals(
            ConflictListQuery(
                search = "doe",
                relationship = ConflictRelationship.ADVERSE_PARTY,
                matterStatus = ConflictMatterStatus.CLOSED,
                includeDeleted = true,
                limit = 10,
                after = id,
            ),
            parse(" doe ", "adverse_party", "closed", "true", "10", encodeCursor(id)),
        )
    }

    @Test
    fun `a blank search is no search`() {
        assertEquals(null, parse(q = "  ").search)
    }

    @Test
    fun `every invalid parameter is reported in one 422`() {
        val e =
            assertThrows<ApiException> {
                parse("x".repeat(201), "client", "pending", "yes", "0", "not-a-cursor")
            }
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, e.status)
        assertEquals(
            listOf("q", "relationship", "matterStatus", "includeDeleted", "limit", "cursor"),
            e.fields!!.map { it.field },
        )
    }

    @Test
    fun `the cursor round-trips and carries only the entry ID`() {
        val id = UUID.randomUUID()
        assertEquals(id, decodeCursor(encodeCursor(id)))
    }

    @Test
    fun `toString leaves out the search term`() {
        assertFalse(parse(q = "Jane Doe").toString().contains("Jane"))
    }
}
