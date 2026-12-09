package com.clientintake.coreapi.drafting

import com.clientintake.coreapi.db.jooq.enums.MatterType
import com.clientintake.coreapi.intake.IntakePayloads
import com.clientintake.coreapi.llm.LlmMessage
import com.clientintake.coreapi.llm.LlmRole
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.File

/** Synthetic intake only (`IntakePayloads`): no real client data in tests or snapshots. */
class DraftPromptTest {
    private fun text(messages: List<LlmMessage>) =
        "# PROMPT_VERSION $PROMPT_VERSION\n" + messages.joinToString("\n") { "## ${it.role.wireName}\n${it.content}\n" }

    /**
     * Snapshot of the full prompt, to catch unplanned changes. The v1 cases pin that stored v1 submissions still get
     * the prompt they got before question set v2. After an intended change, bump [PROMPT_VERSION], run
     * with `UPDATE_GOLDEN=true`, and review the diff of `src/test/resources/drafting/prompt/` before committing.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("snapshotCases")
    fun `prompt snapshot`(
        name: String,
        intake: DraftingIntake,
        template: MatterTemplate,
    ) {
        val file = File("src/test/resources/drafting/prompt/$name.txt")
        val actual = text(buildDraftPrompt(intake, template))
        if (System.getenv("UPDATE_GOLDEN") == "true") file.writeText(actual, Charsets.UTF_8)

        assertEquals(file.readText(Charsets.UTF_8), actual)
    }

    @Test
    fun `the prompt is a system message and a user message with the template and the client facts`() {
        val messages = buildDraftPrompt(DraftAnalysisFixtures.motorVehicleIntake(), NEGLIGENCE_TEMPLATE)

        assertEquals(listOf(LlmRole.SYSTEM, LlmRole.USER), messages.map { it.role })
        val user = messages[1].content
        NEGLIGENCE_TEMPLATE.statutes.forEach { assertTrue(user.contains(it)) }
        NEGLIGENCE_TEMPLATE.elements.forEach { assertTrue(user.contains(it)) }
        assertTrue(user.contains("Plaintiff: ${IntakePayloads.CLIENT_NAME}"))
        assertTrue(user.contains("Defendant(s): Northgate Property Management Inc."))
        assertTrue(user.endsWith("The client's account:\n${IntakePayloads.NARRATIVE}"))
    }

    @Test
    fun `contact details are never part of the prompt`() {
        val prompt = text(buildDraftPrompt(DraftAnalysisFixtures.motorVehicleIntake(), NEGLIGENCE_TEMPLATE))

        assertFalse(prompt.contains(IntakePayloads.CLIENT_EMAIL))
        assertFalse(prompt.contains("555-0100"))
    }

    @Test
    fun `unanswered questions are marked not stated so the model records gaps`() {
        val answers = IntakePayloads.slipAndFallAnswersV1().apply { remove("outcomeSought") }
        val user =
            buildDraftPrompt(
                DraftAnalysisFixtures.intake(MatterType.PI_SLIP_AND_FALL, answers, "1"),
                OCCUPIERS_LIABILITY_TEMPLATE,
            )[1].content

        assertTrue(user.contains("Outcome sought: not stated"))
        assertTrue(user.contains("Maintenance practices: not stated"))
    }

    @Test
    fun `answers outside the submission's question set are still given to the model`() {
        val answers = IntakePayloads.slipAndFallAnswers().apply { put("weatherConditions", "Icy") }
        val intake = DraftAnalysisFixtures.intake(MatterType.PI_SLIP_AND_FALL, answers, "2")

        assertTrue(buildDraftPrompt(intake, OCCUPIERS_LIABILITY_TEMPLATE)[1].content.contains("Weather conditions: Icy"))
    }

    @Test
    fun `a v2 intake gives the model its date, account, defendants, and the other driver's insurer`() {
        val user = buildDraftPrompt(DraftAnalysisFixtures.motorVehicleIntake(), NEGLIGENCE_TEMPLATE)[1].content

        assertTrue(user.contains("When it happened: around March 2024"))
        assertTrue(user.endsWith("The client's account:\n${IntakePayloads.NARRATIVE}"))
        assertTrue(user.contains("Defendant(s): Northgate Property Management Inc."))
        assertTrue(user.contains("Other driver insurer: Crestline Insurance Company"))
    }

    @Test
    fun `a v2 prompt leaves out the v1 questions the client was never asked`() {
        val user = buildDraftPrompt(DraftAnalysisFixtures.slipAndFallIntake(), OCCUPIERS_LIABILITY_TEMPLATE)[1].content

        assertFalse(user.contains("Others involved:"))
        assertFalse(user.contains("Outcome sought:"))
    }

    @Test
    fun `a v2 intake with no opposing parties leaves the defendants not stated`() {
        val answers = IntakePayloads.motorVehicleAnswers().apply { remove("opposingParties") }
        val intake = DraftAnalysisFixtures.intake(MatterType.PI_MOTOR_VEHICLE, answers, "2")

        assertTrue(buildDraftPrompt(intake, NEGLIGENCE_TEMPLATE)[1].content.contains("Defendant(s): [not stated]"))
    }

    @Test
    fun `retry feedback lists each problem`() {
        val feedback = retryFeedback(listOf("relief is blank.", "Schema: $.gaps: required property 'gaps' not found"))

        assertEquals(LlmRole.USER, feedback.role)
        assertTrue(feedback.content.contains("- relief is blank.\n- Schema: $.gaps"))
    }

    @Test
    fun `intake keeps client data out of toString`() {
        assertEquals("DraftingIntake(matterType=pi_motor_vehicle)", DraftAnalysisFixtures.motorVehicleIntake().toString())
    }

    @Test
    fun `question keys become readable labels`() {
        assertEquals("Client in vehicle", humanize("clientInVehicle"))
        assertEquals("Occurred on", humanize("occurredOn"))
    }

    companion object {
        @JvmStatic
        fun snapshotCases() =
            listOf(
                arrayOf("motor-vehicle", DraftAnalysisFixtures.motorVehicleIntakeV1(), NEGLIGENCE_TEMPLATE),
                arrayOf("slip-and-fall", DraftAnalysisFixtures.slipAndFallIntakeV1(), OCCUPIERS_LIABILITY_TEMPLATE),
                arrayOf("motor-vehicle-v2", DraftAnalysisFixtures.motorVehicleIntake(), NEGLIGENCE_TEMPLATE),
                arrayOf("slip-and-fall-v2", DraftAnalysisFixtures.slipAndFallIntake(), OCCUPIERS_LIABILITY_TEMPLATE),
            )
    }
}
