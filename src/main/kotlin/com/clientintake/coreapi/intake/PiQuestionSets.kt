package com.clientintake.coreapi.intake

import com.clientintake.coreapi.db.jooq.enums.MatterType

// Personal Injury question sets (PRI-17), from the prototype form and the "Client Intake/Pleadings Generator" doc.
// PROVISIONAL: Product is still finalising the PI question set (LLD §5). To change it, edit the lists below and bump
// the version of each matter type whose questions changed; core-web-app must send the same keys.

private val YES_NO_UNSURE = listOf("yes", "no", "unsure")

/** The prototype's "what happened" questions, asked for every PI matter. */
private val INCIDENT =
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
private val IMPACT =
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

private val MOTOR_VEHICLE =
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

private val SLIP_AND_FALL =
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

/** The current question set for each matter type accepted by `POST /public/intake`. */
val INTAKE_SCHEMAS: Map<MatterType, IntakeSchema> =
    listOf(
        IntakeSchema(MatterType.PI_MOTOR_VEHICLE, "1", INCIDENT + MOTOR_VEHICLE + IMPACT),
        IntakeSchema(MatterType.PI_SLIP_AND_FALL, "1", INCIDENT + SLIP_AND_FALL + IMPACT),
    ).associateBy { it.matterType }
