package com.clientintake.coreapi.intake

import com.clientintake.coreapi.db.jooq.enums.MatterType

// Personal Injury question sets. Version 1 (PRI-17) came from the prototype form and the "Client Intake/Pleadings
// Generator" doc; version 2 (PRI-54) is Product's review of it. Submissions keep the version they were validated
// against, and drafting renders their answers in that version's order, so a published version never changes. To
// change the questions, add a new version (and make it current in INTAKE_SCHEMAS); core-web-app must send its keys.

private val YES_NO_UNSURE = listOf("yes", "no", "unsure")

// Version 1. Frozen: stored submissions were validated against it.

/** The prototype's "what happened" questions, asked for every PI matter. */
private val INCIDENT_V1 =
    listOf(
        // Names are checked for conflicts (LLD §8.2).
        TextListQuestion("opposingParties", required = true),
        TextListQuestion("othersInvolved"),
        // Free text: an approximate date ("around March 2024") is fine.
        TextQuestion("occurredOn", required = true, maxLength = SHORT_TEXT),
        TextQuestion("narrative", required = true, minLength = 20, maxLength = 10_000),
        TextQuestion("outcomeSought"),
    )

/** The questions asked after the sub-type follow-ups, for every PI matter. */
private val IMPACT_V1 =
    listOf(
        TextQuestion("injuries", required = true),
        TextQuestion("medicalTreatment"),
        TextQuestion("lostIncome"),
        ChoiceQuestion("reportedIncident", YES_NO_UNSURE),
        ChoiceQuestion("contactedInsurer", YES_NO_UNSURE),
        ChoiceQuestion("signedDocuments", YES_NO_UNSURE),
        ChoiceQuestion("startedClaim", YES_NO_UNSURE),
        TextQuestion("priorStepsDetails"),
    )

private val MOTOR_VEHICLE_V1 =
    listOf(
        GroupListQuestion(
            "vehicles",
            required = true,
            questions =
                listOf(
                    ChoiceQuestion("clientInVehicle", listOf("yes", "no")),
                    TextQuestion("description", maxLength = SHORT_TEXT),
                    TextQuestion("driver", maxLength = SHORT_TEXT),
                    TextQuestion("directionOfTravel", maxLength = SHORT_TEXT),
                    // What this vehicle's driver did.
                    TextQuestion("actions"),
                ),
        ),
        TextQuestion("trafficSignals"),
        TextQuestion("pointOfImpact"),
        ChoiceQuestion("policeAttended", YES_NO_UNSURE),
        TextQuestion("policeDetails"),
        TextQuestion("witnesses"),
        TextQuestion("insurance"),
        ChoiceQuestion("accidentBenefitsClaim", YES_NO_UNSURE),
    )

private val SLIP_AND_FALL_V1 =
    listOf(
        TextQuestion("causeOfFall", required = true),
        TextQuestion("location", required = true),
        TextQuestion("observedBeforeFall"),
        TextQuestion("premisesController"),
        ChoiceQuestion("hazardReported", YES_NO_UNSURE),
        ChoiceQuestion("photosOrVideo", YES_NO_UNSURE),
        // Optional: the client is never asked to speculate.
        TextQuestion("maintenancePractices"),
    )

// Version 2 (PRI-54). The "what happened" section is gone: its date and account are asked first in each matter's own
// section, under the same keys, because drafting reads them (`occurredOn`, `narrative`, `opposingParties`).

/** Free text: an approximate date ("around March 2024") is fine. Needed for the limitation period. */
private fun occurredOn() = TextQuestion("occurredOn", required = true, maxLength = SHORT_TEXT)

private fun narrative() = TextQuestion("narrative", required = true, minLength = 20, maxLength = 10_000)

/** Names checked for conflicts (LLD §8.2) and used as the defendants. Optional: the client may not know them. */
private fun opposingParties() = TextListQuestion("opposingParties")

/** The injury and prior-steps questions, asked after the matter's own section. */
private val IMPACT_V2 =
    listOf(
        TextQuestion("injuries", required = true),
        TextQuestion("medicalTreatment"), // attachment area: medical
        TextQuestion("lostIncome"), // attachment area: income
        ChoiceQuestion("contactedInsurer", YES_NO_UNSURE),
        ChoiceQuestion("signedDocuments", YES_NO_UNSURE),
        ChoiceQuestion("startedClaim", YES_NO_UNSURE),
        TextQuestion("priorStepsDetails"),
    )

private val MOTOR_VEHICLE_V2 =
    listOf(
        occurredOn(),
        GroupListQuestion(
            "vehicles",
            required = true,
            questions =
                listOf(
                    ChoiceQuestion("clientInVehicle", listOf("yes", "no")),
                    TextQuestion("description", maxLength = SHORT_TEXT),
                    // The driver of the client's own vehicle may be someone else.
                    TextQuestion("driver", maxLength = SHORT_TEXT),
                ),
        ),
        narrative(),
        TextQuestion("trafficSignals"),
        TextQuestion("pointOfImpact"),
        ChoiceQuestion("policeAttended", YES_NO_UNSURE),
        ChoiceQuestion("policeReportFiled", YES_NO_UNSURE), // attachment area on yes: police_report
        TextQuestion("witnesses"),
        // The client's own insurer only; the other driver's is otherDriverInsurer.
        TextQuestion("insurance"),
        ChoiceQuestion("accidentBenefitsClaim", YES_NO_UNSURE),
    )

/** "Other driver information", the collision form's last section. */
private val OTHER_DRIVER_V2 =
    listOf(
        // The other driver and, if different, the vehicle's owner.
        opposingParties(),
        // Conflict-checked like opposingParties (insurers are common adverse parties), but never a defendant.
        TextQuestion("otherDriverInsurer", maxLength = SHORT_TEXT),
        // Phone number, licence plate, and policy number.
        TextQuestion("otherDriverDetails"),
    )

private val SLIP_AND_FALL_V2 =
    listOf(
        occurredOn(),
        narrative(),
        TextQuestion("location", required = true),
        TextQuestion("observedBeforeFall"),
        ChoiceQuestion("ownerInfoKnown", listOf("yes", "no")),
        // The property owner's name, on yes.
        opposingParties(),
        TextQuestion("ownerDetails"),
        ChoiceQuestion("hazardReported", YES_NO_UNSURE),
        ChoiceQuestion("photosOrVideo", YES_NO_UNSURE), // attachment area on yes: photos
        // Optional: the client is never asked to speculate.
        TextQuestion("maintenancePractices"),
        TextQuestion("witnesses"),
    )

/** Every version of every question set, for reading stored submissions. */
private val QUESTION_SETS: List<IntakeSchema> =
    listOf(
        IntakeSchema(MatterType.PI_MOTOR_VEHICLE, "1", INCIDENT_V1 + MOTOR_VEHICLE_V1 + IMPACT_V1),
        IntakeSchema(MatterType.PI_SLIP_AND_FALL, "1", INCIDENT_V1 + SLIP_AND_FALL_V1 + IMPACT_V1),
        IntakeSchema(MatterType.PI_MOTOR_VEHICLE, "2", MOTOR_VEHICLE_V2 + IMPACT_V2 + OTHER_DRIVER_V2),
        IntakeSchema(MatterType.PI_SLIP_AND_FALL, "2", SLIP_AND_FALL_V2 + IMPACT_V2),
    )

/** The question set a stored submission was validated against (`answers_schema_version`), or null if unknown. */
fun questionSet(
    matterType: MatterType,
    version: String,
): IntakeSchema? = QUESTION_SETS.firstOrNull { it.matterType == matterType && it.version == version }

/** The current question set for each matter type accepted by `POST /public/intake`. */
val INTAKE_SCHEMAS: Map<MatterType, IntakeSchema> =
    QUESTION_SETS.groupBy { it.matterType }.mapValues { (_, sets) -> sets.maxBy { it.version.toInt() } }
