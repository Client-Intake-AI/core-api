package com.clientintake.coreapi.conflicts

import com.clientintake.coreapi.db.jooq.enums.ConflictMatchedOn
import com.clientintake.coreapi.db.jooq.enums.ConflictRisk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.util.UUID

/**
 * The prototype's four seeded `CONFLICT_REGISTER` records give the same matches here as in the prototype
 * (`IntakePortalAndClaimDrafter.jsx`). Expected results were produced by running the prototype's
 * `matchAgainstRegister` on each input, with "high" written as exact and "medium" as possible.
 */
class PrototypeRegressionTest {
    @ParameterizedTest(name = "\"{0}\"")
    @MethodSource("prototypeResults")
    fun `the prototype's seed records give the prototype's matches`(
        entered: String,
        expected: List<Pair<String, ConflictRisk>>,
    ) {
        val matches = TokenOverlapConflictMatcher().match(listOf(entered), SEED_RECORDS)

        assertEquals(expected.map { (name, risk) -> NAMES_BY_ID.getValue(name) to risk }, matches.map { it.recordId to it.risk })
        matches.forEach { assertEquals(ConflictMatchedOn.NAME, it.matchedOn) }
    }

    companion object {
        private const val NORTHGATE = "Northgate Property Management Inc."
        private const val ABC = "ABC Holdings Ltd."
        private const val SMITH = "Robert B. Smith"
        private const val CRESTLINE = "Crestline Insurance Company"

        private val SEED_RECORDS = listOf(NORTHGATE, ABC, SMITH, CRESTLINE).map { ConflictCandidate(UUID.randomUUID(), it) }
        private val NAMES_BY_ID = SEED_RECORDS.associate { it.name to it.id }

        private fun exact(name: String) = name to ConflictRisk.EXACT

        private fun possible(name: String) = name to ConflictRisk.POSSIBLE

        @JvmStatic
        fun prototypeResults(): List<Arguments> =
            listOf(
                Arguments.of("Northgate Property Management Inc.", listOf(exact(NORTHGATE))),
                Arguments.of("northgate property management", listOf(exact(NORTHGATE))),
                Arguments.of("NORTHGATE PROPERTY MGMT", listOf(possible(NORTHGATE))),
                Arguments.of("Northgate", listOf(possible(NORTHGATE))),
                Arguments.of("ABC Holdings Ltd.", listOf(exact(ABC))),
                Arguments.of("ABC Holdings Limited", listOf(exact(ABC))),
                Arguments.of("A.B.C. Holdings", listOf(possible(ABC))),
                Arguments.of("ABC", listOf(possible(ABC))),
                Arguments.of("Holdings", listOf(possible(ABC))),
                Arguments.of("Robert B. Smith", listOf(exact(SMITH))),
                Arguments.of("Robert Smith", listOf(possible(SMITH))),
                Arguments.of("Smith", listOf(possible(SMITH))),
                Arguments.of("Bob Smith", listOf(possible(SMITH))),
                Arguments.of("R. B. Smith", listOf(possible(SMITH))),
                Arguments.of("Jane Doe", emptyList<Pair<String, ConflictRisk>>()),
                Arguments.of("Crestline Insurance Company", listOf(exact(CRESTLINE))),
                Arguments.of("Crestline Insurance Co.", listOf(exact(CRESTLINE))),
                Arguments.of("Crest", listOf(possible(CRESTLINE))),
                Arguments.of("State Farm Insurance", listOf(possible(CRESTLINE))),
                Arguments.of("Inc.", emptyList<Pair<String, ConflictRisk>>()),
                Arguments.of("  ", emptyList<Pair<String, ConflictRisk>>()),
                Arguments.of("", emptyList<Pair<String, ConflictRisk>>()),
                Arguments.of(
                    "Northgate Property Management Inc. and Crestline Insurance Company",
                    listOf(possible(NORTHGATE), possible(CRESTLINE)),
                ),
                Arguments.of("Property Pros Ltd.", listOf(possible(NORTHGATE))),
                Arguments.of("Smithson Roofing", emptyList<Pair<String, ConflictRisk>>()),
                Arguments.of("Acme Corp", emptyList<Pair<String, ConflictRisk>>()),
            )
    }
}
