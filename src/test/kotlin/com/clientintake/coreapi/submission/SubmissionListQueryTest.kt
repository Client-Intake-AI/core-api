package com.clientintake.coreapi.submission

import com.clientintake.coreapi.db.jooq.enums.ConflictStatus
import com.clientintake.coreapi.db.jooq.enums.MatterType
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import com.clientintake.coreapi.error.ApiException
import io.micronaut.http.HttpStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.OffsetDateTime
import java.util.Base64
import java.util.UUID

class SubmissionListQueryTest {
    private fun parse(
        status: String? = null,
        conflictStatus: String? = null,
        assignedTo: String? = null,
        matterType: String? = null,
        limit: String? = null,
        cursor: String? = null,
    ) = SubmissionListQuery.parse(status, conflictStatus, assignedTo, matterType, limit, cursor)

    private fun failedFields(block: () -> Unit): List<String> {
        val error = assertThrows<ApiException>(block)
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, error.status)
        assertEquals("VALIDATION_FAILED", error.code)
        return error.fields!!.map { it.field }
    }

    @Test
    fun `no parameters means no filters and the default page size`() {
        assertEquals(SubmissionListQuery(limit = DEFAULT_PAGE_SIZE), parse())
    }

    @Test
    fun `filter values are parsed from their database literals`() {
        val user = UUID.randomUUID()

        val query = parse("conflict_review", "review_needed", user.toString(), "pi_slip_and_fall", "50")

        assertEquals(
            SubmissionListQuery(SubmissionStatus.CONFLICT_REVIEW, ConflictStatus.REVIEW_NEEDED, user, MatterType.PI_SLIP_AND_FALL, 50),
            query,
        )
    }

    @Test
    fun `every invalid parameter is reported in one 422`() {
        val fields = failedFields { parse("CONFLICT_REVIEW", "nope", "not-a-uuid", "wills", "0", "%%%") }

        assertEquals(listOf("status", "conflictStatus", "assignedTo", "matterType", "limit", "cursor"), fields)
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "101", "-1", "ten", ""])
    fun `a limit outside 1 to 100 is refused`(limit: String) {
        assertEquals(listOf("limit"), failedFields { parse(limit = limit) })
    }

    @Test
    fun `error messages never echo the submitted value`() {
        val error = assertThrows<ApiException> { parse(status = "Jane Client", assignedTo = "Jane Client") }

        error.fields!!.forEach { assertFalse(it.message.contains("Jane"), it.message) }
    }

    @Test
    fun `a cursor round-trips through its encoding`() {
        val cursor = QueueCursor(OffsetDateTime.parse("2026-12-06T10:15:30.123456Z"), UUID.randomUUID())

        assertEquals(cursor, QueueCursor.decode(cursor.encode()))
        assertEquals(cursor, parse(cursor = cursor.encode()).after)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "!!!", "bm8tc2VwYXJhdG9y", "MjAyNi0xMi0wNnxub3QtYS11dWlk"])
    fun `a malformed cursor decodes to nothing`(value: String) {
        assertNull(QueueCursor.decode(value))
    }

    @Test
    fun `a cursor with a bad timestamp decodes to nothing`() {
        val value = Base64.getUrlEncoder().encodeToString("yesterday|${UUID.randomUUID()}".toByteArray())

        assertNull(QueueCursor.decode(value))
    }
}
