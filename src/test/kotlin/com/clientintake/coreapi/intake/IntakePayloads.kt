package com.clientintake.coreapi.intake

import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode

/**
 * Synthetic intake payloads. Distinctive values (the `Zebulon` client, the `Quixote` narrative) let tests search the
 * logs for them. Each call returns a fresh mutable copy for a test to break.
 */
object IntakePayloads {
    private val json = JsonMapper.createDefault()

    const val CLIENT_NAME = "Zebulon Testclient"
    const val CLIENT_EMAIL = "zebulon@example.test"
    const val NARRATIVE = "Quixote narrative: the other car ran the red light and hit my driver side door."

    fun motorVehicleAnswers(): MutableMap<String, Any?> =
        (
            incident() +
                mapOf(
                    "vehicles" to
                        listOf(
                            mapOf("clientInVehicle" to "yes", "driver" to "Me", "directionOfTravel" to "North"),
                            mapOf("clientInVehicle" to "no", "driver" to "Other driver", "actions" to "Ran the light"),
                        ),
                    "trafficSignals" to "Red for the other driver",
                    "pointOfImpact" to "Driver side door",
                    "policeAttended" to "yes",
                    "witnesses" to "A pedestrian",
                    "accidentBenefitsClaim" to "unsure",
                ) + impact()
        ).toMutableMap()

    fun slipAndFallAnswers(): MutableMap<String, Any?> =
        (
            incident() +
                mapOf(
                    "causeOfFall" to "Spilled liquid",
                    "location" to "Aisle 4 near the entrance",
                    "observedBeforeFall" to "Nothing, no sign",
                    "premisesController" to "The store",
                    "hazardReported" to "unsure",
                    "photosOrVideo" to "yes",
                ) + impact()
        ).toMutableMap()

    fun request(
        matterType: String = "pi_motor_vehicle",
        answers: Map<String, Any?> = if (matterType == "pi_slip_and_fall") slipAndFallAnswers() else motorVehicleAnswers(),
    ): MutableMap<String, Any?> =
        mutableMapOf(
            "fullName" to CLIENT_NAME,
            "email" to CLIENT_EMAIL,
            "phone" to "(416) 555-0100",
            "matterType" to matterType,
            "answers" to answers,
            "disclaimerAcknowledged" to true,
        )

    fun toJson(value: Any): String = json.writeValueAsString(value)

    fun toNode(value: Any): JsonNode = json.readValue(toJson(value), JsonNode::class.java)!!

    private fun incident() =
        mapOf(
            "opposingParties" to listOf("Northgate Property Management Inc."),
            "othersInvolved" to listOf("Crestline Insurance Company"),
            "occurredOn" to "around March 2024",
            "narrative" to NARRATIVE,
            "outcomeSought" to "Compensation",
        )

    private fun impact() =
        mapOf(
            "injuries" to "Broken wrist",
            "medicalTreatment" to "Physiotherapy",
            "reportedIncident" to "yes",
            "contactedInsurer" to "no",
            "signedDocuments" to "no",
            "startedClaim" to "no",
        )
}
