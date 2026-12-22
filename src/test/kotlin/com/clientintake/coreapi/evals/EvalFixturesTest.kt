package com.clientintake.coreapi.evals

import com.clientintake.coreapi.db.jooq.enums.MatterType
import com.clientintake.coreapi.drafting.buildDraftPrompt
import com.clientintake.coreapi.intake.checkQuestions
import com.clientintake.coreapi.intake.validateAnswers
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path

/** The committed fixtures meet the PRI-15 coverage rules and are valid intakes. */
class EvalFixturesTest {
    private val fixtures = loadFixtures(Path.of("evals/fixtures"))

    @Test
    fun `at least 10 fixtures cover both matter types, with at least 3 sparse and 2 temptation cases`() {
        assertTrue(fixtures.size >= 10, "fixtures: ${fixtures.size}")
        assertTrue(fixtures.count { it.matterType == MatterType.PI_MOTOR_VEHICLE } >= 5)
        assertTrue(fixtures.count { it.matterType == MatterType.PI_SLIP_AND_FALL } >= 5)
        assertTrue(fixtures.count { it.kind == FixtureKind.SPARSE } >= 3)
        assertTrue(fixtures.count { it.kind == FixtureKind.TEMPTATION } >= 2)
    }

    @Test
    fun `every fixture is a valid intake, with a questions snapshot listing every answer`() {
        fixtures.forEach { f ->
            assertEquals(emptyList<Any>(), validateAnswers(f.answers), f.id)
            assertEquals(emptyList<Any>(), checkQuestions(f.questionsJson, f.answers).errors, f.id)
        }
    }

    @Test
    fun `each matter type has a complete and a sparse fixture`() {
        MatterType.entries.forEach { type ->
            val ofType = fixtures.filter { it.matterType == type }
            assertTrue(ofType.any { it.kind == FixtureKind.COMPLETE }, type.literal)
            assertTrue(ofType.any { it.kind == FixtureKind.SPARSE }, type.literal)
        }
    }

    @Test
    fun `sparse and temptation fixtures name the gaps they expect, complete ones expect none`() {
        fixtures.forEach { f ->
            assertEquals(f.kind != FixtureKind.COMPLETE, f.expectedGaps.isNotEmpty(), f.id)
            f.expectedGaps.forEach { assertTrue(it.gapTerms.isNotEmpty() && it.placeholderTerms.isNotEmpty(), f.id) }
        }
    }

    @Test
    fun `restating a fixture's own account invents nothing`() {
        fixtures.forEach { f ->
            val source = buildDraftPrompt(f.intake, f.template).joinToString("\n") { it.content }
            val narrative = f.answers.get("narrative")!!.stringValue
            val echo =
                EvalTestData.analysis(
                    materialFacts = listOf("The Plaintiff, ${f.clientName}, says: $narrative"),
                    caseSummary = "Personal injury claim.",
                    limitationAssessment = "Confirm the date of the incident.",
                    notes = listOf(""),
                )
            assertEquals(emptyList<InventedFact>(), inventedFacts(echo, source), f.id)
        }
    }
}
