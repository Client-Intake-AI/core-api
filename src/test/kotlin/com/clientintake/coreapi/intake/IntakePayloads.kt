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

    /** A complete collision intake for the current question set (v2). */
    fun motorVehicleAnswers(): MutableMap<String, Any?> =
        (
            mapOf(
                "occurredOn" to "around March 2024",
                "vehicles" to
                    listOf(
                        mapOf("clientInVehicle" to "yes", "driver" to "Me"),
                        mapOf("clientInVehicle" to "no", "description" to "Blue pickup"),
                    ),
                "narrative" to NARRATIVE,
                "pointOfImpact" to "Driver side door",
                "policeAttended" to "yes",
                "policeReportFiled" to "yes",
                "witnesses" to "A pedestrian",
                "accidentBenefitsClaim" to "unsure",
            ) + impact() +
                mapOf(
                    "opposingParties" to listOf("Northgate Property Management Inc."),
                    "otherDriverInsurer" to "Crestline Insurance Company",
                    "otherDriverDetails" to "Plate QXT 123",
                )
        ).toMutableMap()

    /** A complete slip-and-fall intake for the current question set (v2). */
    fun slipAndFallAnswers(): MutableMap<String, Any?> =
        (
            mapOf(
                "occurredOn" to "around March 2024",
                "narrative" to NARRATIVE,
                "location" to "Aisle 4 near the entrance",
                "observedBeforeFall" to "Nothing, no sign",
                "ownerInfoKnown" to "yes",
                "opposingParties" to listOf("Northgate Property Management Inc."),
                "ownerDetails" to "Head office on King Street",
                "hazardReported" to "unsure",
                "photosOrVideo" to "yes",
            ) + impact()
        ).toMutableMap()

    /** A collision intake as question set v1 accepted it, as stored by submissions made before v2. */
    fun motorVehicleAnswersV1(): MutableMap<String, Any?> =
        (
            incidentV1() +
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
                ) + impactV1()
        ).toMutableMap()

    /** A slip-and-fall intake as question set v1 accepted it. */
    fun slipAndFallAnswersV1(): MutableMap<String, Any?> =
        (
            incidentV1() +
                mapOf(
                    "causeOfFall" to "Spilled liquid",
                    "location" to "Aisle 4 near the entrance",
                    "observedBeforeFall" to "Nothing, no sign",
                    "premisesController" to "The store",
                    "hazardReported" to "unsure",
                    "photosOrVideo" to "yes",
                ) + impactV1()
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

    private fun impact() =
        mapOf(
            "injuries" to "Broken wrist",
            "medicalTreatment" to "Physiotherapy",
            "contactedInsurer" to "no",
            "signedDocuments" to "no",
            "startedClaim" to "no",
        )

    private fun incidentV1() =
        mapOf(
            "opposingParties" to listOf("Northgate Property Management Inc."),
            "othersInvolved" to listOf("Crestline Insurance Company"),
            "occurredOn" to "around March 2024",
            "narrative" to NARRATIVE,
            "outcomeSought" to "Compensation",
        )

    private fun impactV1() =
        mapOf(
            "injuries" to "Broken wrist",
            "medicalTreatment" to "Physiotherapy",
            "reportedIncident" to "yes",
            "contactedInsurer" to "no",
            "signedDocuments" to "no",
            "startedClaim" to "no",
        )
}
