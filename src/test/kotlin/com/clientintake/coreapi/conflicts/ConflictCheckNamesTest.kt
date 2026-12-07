package com.clientintake.coreapi.conflicts

import com.clientintake.coreapi.db.jooq.enums.ConflictStatus
import com.clientintake.coreapi.intake.IntakePayloads
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime

class ConflictCheckNamesTest {
    @Test
    fun `entered names are the client, then opposing parties, then others involved`() {
        val answers = IntakePayloads.toNode(mapOf("opposingParties" to listOf("A Corp", "B Ltd"), "othersInvolved" to listOf("C")))

        assertEquals(listOf("Client", "A Corp", "B Ltd", "C"), enteredNames("Client", answers))
    }

    @Test
    fun `missing or non-list name answers add no names`() {
        val answers = IntakePayloads.toNode(mapOf("opposingParties" to "not a list", "narrative" to "Quixote"))

        assertEquals(listOf("Client"), enteredNames("Client", answers))
    }

    @Test
    fun `recheck is needed only when a completed check is older than the last list change`() {
        val earlier = OffsetDateTime.parse("2026-01-01T00:00:00Z")
        val later = earlier.plusSeconds(1)

        assertTrue(recheckNeeded(ConflictStatus.CLEAR, earlier, later))
        assertFalse(recheckNeeded(ConflictStatus.CLEAR, later, earlier))
        assertFalse(recheckNeeded(ConflictStatus.CLEAR, earlier, earlier))
        assertFalse(recheckNeeded(ConflictStatus.CLEAR, earlier, null), "list never changed")
        assertFalse(recheckNeeded(ConflictStatus.FAILED, null, later), "never completed a check")
        assertFalse(recheckNeeded(ConflictStatus.PENDING, earlier, later), "a check is queued")
        assertTrue(recheckNeeded(ConflictStatus.FAILED, earlier, later))
    }
}
