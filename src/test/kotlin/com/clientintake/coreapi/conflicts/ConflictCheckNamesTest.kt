package com.clientintake.coreapi.conflicts

import com.clientintake.coreapi.db.jooq.enums.ConflictStatus
import com.clientintake.coreapi.intake.IntakePayloads
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.OffsetDateTime

class ConflictCheckNamesTest {
    @Test
    fun `entered names are the client, then opposing parties, then others involved`() {
        val answers = IntakePayloads.toNode(mapOf("opposingParties" to listOf("A Corp", "B Ltd"), "othersInvolved" to listOf("C")))

        assertEquals(listOf("Client", "A Corp", "B Ltd", "C"), enteredNames("Client", answers))
    }

    @Test
    fun `a v2 collision adds the other driver's insurer after the opposing parties`() {
        val answers = IntakePayloads.toNode(IntakePayloads.motorVehicleAnswers())

        assertEquals(
            listOf("Client", "Northgate Property Management Inc.", "Crestline Insurance Company"),
            enteredNames("Client", answers),
        )
    }

    @Test
    fun `missing or wrongly typed name answers add no names`() {
        val answers =
            IntakePayloads.toNode(mapOf("opposingParties" to 7, "otherDriverInsurer" to listOf(1), "narrative" to "Quixote"))

        assertEquals(listOf("Client"), enteredNames("Client", answers))
    }

    @Test
    fun `no other parties when no opposing party, other person, or insurer is named`() {
        assertTrue(noOtherParties(IntakePayloads.toNode(emptyMap<String, Any>())))
        assertTrue(noOtherParties(IntakePayloads.toNode(mapOf("opposingParties" to emptyList<String>(), "narrative" to "Quixote"))))
        assertTrue(
            noOtherParties(IntakePayloads.toNode(mapOf("otherDriverInsurer" to "  ", "othersInvolved" to listOf("Inc.")))),
            "names the matcher skips don't count",
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["opposingParties", "othersInvolved", "otherDriverInsurer"])
    fun `any one named party is enough`(key: String) {
        val value: Any = if (key == "otherDriverInsurer") "Crestline" else listOf("Crestline")

        assertFalse(noOtherParties(IntakePayloads.toNode(mapOf(key to value))))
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
