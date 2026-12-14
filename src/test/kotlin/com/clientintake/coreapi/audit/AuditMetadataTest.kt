package com.clientintake.coreapi.audit

import com.clientintake.coreapi.db.jooq.enums.ConflictResolution
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import java.util.UUID

class AuditMetadataTest {
    @Test
    fun `metadata with allowlisted keys and ID, count, flag, or enum values is accepted`() {
        assertDoesNotThrow {
            validateAuditMetadata(
                mapOf(
                    "submissionId" to UUID.randomUUID(),
                    "draftVersion" to 2,
                    "rowsAdded" to 10L,
                    "resolution" to ConflictResolution.NO_CONFLICT,
                ),
            )
        }
        assertDoesNotThrow { validateAuditMetadata(emptyMap()) }
    }

    private enum class Field(
        override val auditName: String,
    ) : AuditName {
        NAME("name"),
    }

    @Test
    fun `lists of code-defined names are accepted`() {
        assertDoesNotThrow { validateAuditMetadata(mapOf("changedFields" to listOf(Field.NAME))) }
        assertDoesNotThrow { validateAuditMetadata(mapOf("changedFields" to emptyList<Field>())) }
    }

    @Test
    fun `lists of free text are rejected`() {
        assertThrows<IllegalArgumentException> { validateAuditMetadata(mapOf("changedFields" to listOf("Jane Client"))) }
    }

    @Test
    fun `metadata keys outside the allowlist are rejected`() {
        val error =
            assertThrows<IllegalArgumentException> {
                validateAuditMetadata(mapOf("submissionId" to UUID.randomUUID(), "clientName" to UUID.randomUUID()))
            }
        assertEquals("Audit metadata keys not allowed: [clientName]", error.message)
    }

    @Test
    fun `free-text metadata values are rejected without echoing the value`() {
        val error =
            assertThrows<IllegalArgumentException> { validateAuditMetadata(mapOf("resolution" to "Jane Client said no")) }
        assertFalse(error.message!!.contains("Jane"), error.message)
    }

    @Test
    fun `nested metadata values are rejected`() {
        assertThrows<IllegalArgumentException> {
            validateAuditMetadata(mapOf("submissionId" to mapOf("narrative" to "text")))
        }
    }

    @Test
    fun `audit actions are stored as the snake_case names from the design`() {
        assertEquals(
            listOf(
                "submission_assigned",
                "submission_accepted",
                "submission_declined",
                "conflict_resolved",
                "submission_authorized",
                "submission_reopened_for_conflicts",
                "draft_requested",
                "draft_completed",
                "draft_certified",
                "draft_downloaded",
                "conflict_record_created",
                "conflict_record_updated",
                "conflict_record_deleted",
                "conflict_import_committed",
                "attachment_infected",
                "user_registered",
                "user_approved",
                "user_rejected",
            ),
            AuditAction.entries.map { it.value },
        )
    }
}
