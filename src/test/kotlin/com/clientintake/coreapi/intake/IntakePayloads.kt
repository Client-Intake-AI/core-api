package com.clientintake.coreapi.intake

import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode

/**
 * Synthetic intake payloads. Distinctive values (the `Zebulon` client, the `Quixote` narrative) let tests search the
 * logs for them. Each call returns a fresh mutable copy for a test to break. The questions use question set v2's
 * wording from core-web-app (PRI-54); a client answers core-web-app's current questionnaire, whatever it is.
 */
object IntakePayloads {
    private val json = JsonMapper.createDefault()

    const val CLIENT_NAME = "Zebulon Testclient"
    const val CLIENT_EMAIL = "zebulon@example.test"
    const val NARRATIVE = "Quixote narrative: the other car ran the red light and hit my driver side door."

    /** A complete collision intake (question set v2). */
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

    /** A complete slip-and-fall intake (question set v2). */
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

    /** The questions a collision client is shown (question set v2's wording, PRI-54), in order. */
    fun motorVehicleQuestions(): MutableList<Map<String, Any?>> =
        mutableListOf(
            question("occurredOn", "When did this happen?", COLLISION),
            question(
                "vehicles",
                "Tell us about each vehicle involved",
                COLLISION,
                "group",
                fields =
                    listOf(
                        field("clientInVehicle", "Were you in this vehicle?"),
                        field("description", "The vehicle"),
                        field("driver", "The driver's name"),
                    ),
            ),
            question("narrative", "What happened?", COLLISION),
            question("pointOfImpact", "Where was the impact for both vehicles, roughly?", COLLISION),
            question("policeAttended", "Did the police come to the scene?", COLLISION, "choice", YES_NO_UNSURE),
            question("policeReportFiled", "Was a police report filed? If so, attach it here", COLLISION, "choice", YES_NO_UNSURE),
            question("witnesses", WITNESSES, COLLISION),
            question("insurance", "Your insurance company and policy number, if you have them", COLLISION),
            question(
                "accidentBenefitsClaim",
                "Have you applied for accident benefits from your own insurer?",
                COLLISION,
                "choice",
                YES_NO_UNSURE,
            ),
        ).apply {
            addAll(injuryQuestions())
            add(question("opposingParties", "The other driver and the vehicle owner", OTHER_DRIVER, "textList"))
            add(question("otherDriverInsurer", "Their insurance company", OTHER_DRIVER))
            add(question("otherDriverDetails", "Their phone number, licence plate, and policy number, if you have them", OTHER_DRIVER))
        }

    /** The questions a slip-and-fall client is shown (question set v2's wording), in order. */
    fun slipAndFallQuestions(): MutableList<Map<String, Any?>> =
        mutableListOf(
            question("occurredOn", "When did this happen?", FALL),
            question("narrative", "What happened?", FALL),
            question("location", "Where exactly did you fall?", FALL),
            question("observedBeforeFall", "Did you notice anything out of the ordinary when falling?", FALL),
            question("ownerInfoKnown", "Do you have the information of the owner of the property?", FALL, "choice", YES_NO),
            question("opposingParties", "The property owner's name", FALL, "textList"),
            question("ownerDetails", "Their contact details", FALL),
            question("hazardReported", "Was the hazard reported to anyone?", FALL, "choice", YES_NO_UNSURE),
            question("photosOrVideo", "Are there any photos or video of the area or your fall?", FALL, "choice", YES_NO_UNSURE),
            question("maintenancePractices", "Do you know how the area was usually inspected, cleaned, or maintained?", FALL),
            question("witnesses", WITNESSES, FALL),
        ).apply { addAll(injuryQuestions()) }

    /** One snapshot entry, as core-web-app sends it. */
    fun question(
        key: String,
        label: String,
        section: String? = null,
        kind: String = "text",
        choices: List<Map<String, String>>? = null,
        fields: List<Map<String, String>>? = null,
    ): Map<String, Any?> =
        buildMap {
            put("key", key)
            put("label", label)
            section?.let { put("section", it) }
            put("kind", kind)
            choices?.let { put("choices", it) }
            fields?.let { put("fields", it) }
        }

    fun choice(
        value: String,
        label: String,
    ) = mapOf("value" to value, "label" to label)

    fun field(
        key: String,
        label: String,
    ) = mapOf("key" to key, "label" to label)

    fun request(
        matterType: String = "pi_motor_vehicle",
        answers: Map<String, Any?> = if (matterType == "pi_slip_and_fall") slipAndFallAnswers() else motorVehicleAnswers(),
        questions: List<Map<String, Any?>> = if (matterType == "pi_slip_and_fall") slipAndFallQuestions() else motorVehicleQuestions(),
    ): MutableMap<String, Any?> =
        mutableMapOf(
            "fullName" to CLIENT_NAME,
            "email" to CLIENT_EMAIL,
            "phone" to "(416) 555-0100",
            "matterType" to matterType,
            "answers" to answers,
            "questions" to questions,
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

    private fun injuryQuestions() =
        listOf(
            question("injuries", "How would you best describe your injuries?", INJURIES),
            question("medicalTreatment", "What medical treatment have you received because of the incident?", INJURIES),
            question("lostIncome", "Have you lost income because of what happened?", INJURIES),
            question("contactedInsurer", "$DONE_ANY Contacted an insurance company about this", INJURIES, "choice", YES_NO_UNSURE),
            question("signedDocuments", "$DONE_ANY Signed any documents about this", INJURIES, "choice", YES_NO_UNSURE),
            question("startedClaim", "$DONE_ANY Started a claim or a lawsuit", INJURIES, "choice", YES_NO_UNSURE),
            question("priorStepsDetails", "Tell us more about any of these", INJURIES),
        )

    private const val COLLISION = "About the collision"
    private const val FALL = "About the fall"
    private const val INJURIES = "Injuries and next steps"
    private const val OTHER_DRIVER = "Other driver information"
    private const val WITNESSES = "Did anyone else see what happened? If so, do you have their contact information?"
    private const val DONE_ANY = "Have you already done any of these?"
    private val YES_NO = listOf(choice("yes", "Yes"), choice("no", "No"))
    private val YES_NO_UNSURE = YES_NO + choice("unsure", "Not sure")
}
