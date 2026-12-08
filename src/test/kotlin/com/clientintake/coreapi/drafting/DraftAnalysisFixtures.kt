package com.clientintake.coreapi.drafting

import com.clientintake.coreapi.db.jooq.enums.MatterType
import com.clientintake.coreapi.intake.IntakePayloads
import io.micronaut.json.JsonMapper

/** Synthetic model output and intake for drafting tests. `Xylophone` marks model output so log tests can find it. */
object DraftAnalysisFixtures {
    private val json = JsonMapper.createDefault()

    const val OUTPUT_MARKER = "Xylophone"

    fun analysis(
        materialFacts: List<String> =
            listOf(
                "The Plaintiff, Zebulon Testclient, resides in Ontario. $OUTPUT_MARKER.",
                "On or about [DATE TO BE CONFIRMED], the Defendant's vehicle struck the Plaintiff's vehicle.",
            ),
        relief: List<String> = NEGLIGENCE_TEMPLATE.standardRelief,
        limitationAssessment: String = "The incident occurred around March 2024; confirm the date with the client.",
    ): MutableMap<String, Any?> =
        mutableMapOf(
            "caseSummary" to "Motor vehicle collision; liability appears supported.",
            "relief" to relief,
            "materialFacts" to materialFacts,
            "causesOfAction" to
                listOf(
                    mapOf(
                        "name" to "Negligence",
                        "elements" to
                            listOf(
                                mapOf("element" to "Duty of care", "status" to "supported", "note" to "Drivers owe a duty."),
                                mapOf("element" to "Damages", "status" to "gap", "note" to ""),
                            ),
                    ),
                ),
            "limitationAssessment" to limitationAssessment,
            "gaps" to listOf("Exact date of the collision"),
        )

    fun toJson(value: Any): String = json.writeValueAsString(value)

    fun motorVehicleIntake() =
        DraftingIntake(IntakePayloads.CLIENT_NAME, MatterType.PI_MOTOR_VEHICLE, IntakePayloads.toNode(IntakePayloads.motorVehicleAnswers()))

    fun slipAndFallIntake() =
        DraftingIntake(IntakePayloads.CLIENT_NAME, MatterType.PI_SLIP_AND_FALL, IntakePayloads.toNode(IntakePayloads.slipAndFallAnswers()))
}
