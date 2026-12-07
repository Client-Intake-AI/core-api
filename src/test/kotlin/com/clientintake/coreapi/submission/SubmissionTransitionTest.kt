package com.clientintake.coreapi.submission

import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import com.clientintake.coreapi.error.ApiException
import io.micronaut.http.HttpStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/** Every (status, event) pair, allowed and disallowed, against the transitions listed in LLD §7 and PRI-18. */
class SubmissionTransitionTest {
    @ParameterizedTest(name = "{0} + {1} -> {2}")
    @MethodSource("everyPair")
    fun `each status and event pair either moves to the listed status or is refused as INVALID_STATE`(
        from: SubmissionStatus,
        event: SubmissionEvent,
        expected: SubmissionStatus?,
    ) {
        if (expected != null) {
            assertEquals(expected, transition(from, event))
        } else {
            val error = assertThrows<ApiException> { transition(from, event) }
            assertEquals(HttpStatus.CONFLICT, error.status)
            assertEquals("INVALID_STATE", error.code)
        }
    }

    @Test
    fun `the table covers every status and event`() {
        assertEquals(SubmissionStatus.entries.size * SubmissionEvent.entries.size, everyPair().count())
    }

    @Test
    fun `the refusal message names the status and event only`() {
        val error = assertThrows<ApiException> { transition(SubmissionStatus.NEW, SubmissionEvent.ACCEPT) }
        assertEquals("A submission in new does not allow accept", error.message)
    }

    companion object {
        // Written out from the ticket rather than derived from the implementation, so the two are checked against each other.
        private val allowed =
            """
            new             ASSIGN               triage
            triage          ASSIGN               triage
            triage          ACCEPT               conflict_review
            new             DECLINE              declined
            triage          DECLINE              declined
            conflict_review DECLINE              declined
            conflict_review AUTHORIZE            authorized
            authorized      REOPEN_FOR_CONFLICTS conflict_review
            authorized      DRAFT_COMPLETED      drafted
            drafted         DRAFT_COMPLETED      drafted
            drafted         CERTIFY              certified
            """.trimIndent()
                .lines()
                .map { it.trim().split(Regex("\\s+")) }
                .associate { (from, event, to) -> (status(from) to SubmissionEvent.valueOf(event)) to status(to) }

        private fun status(literal: String) = SubmissionStatus.entries.single { it.literal == literal }

        @JvmStatic
        fun everyPair(): List<Arguments> =
            SubmissionStatus.entries.flatMap { from ->
                SubmissionEvent.entries.map { event -> Arguments.of(from, event, allowed[from to event]) }
            }
    }
}
