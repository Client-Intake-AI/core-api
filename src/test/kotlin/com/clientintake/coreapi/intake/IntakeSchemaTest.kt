package com.clientintake.coreapi.intake

import com.clientintake.coreapi.db.jooq.enums.MatterType
import com.clientintake.coreapi.error.FieldError
import com.clientintake.coreapi.intake.IntakePayloads.motorVehicleAnswers
import com.clientintake.coreapi.intake.IntakePayloads.motorVehicleAnswersV1
import com.clientintake.coreapi.intake.IntakePayloads.slipAndFallAnswers
import com.clientintake.coreapi.intake.IntakePayloads.slipAndFallAnswersV1
import com.clientintake.coreapi.intake.IntakePayloads.toNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class IntakeSchemaTest {
    private val motorVehicle = INTAKE_SCHEMAS.getValue(MatterType.PI_MOTOR_VEHICLE)
    private val slipAndFall = INTAKE_SCHEMAS.getValue(MatterType.PI_SLIP_AND_FALL)

    private fun IntakeSchema.errors(answers: Map<String, Any?>) = validate(toNode(answers))

    private fun fields(errors: List<FieldError>) = errors.map { it.field }

    @Test
    fun `new intakes use question set version 2 for both PI sub-types`() {
        assertEquals(setOf(MatterType.PI_MOTOR_VEHICLE, MatterType.PI_SLIP_AND_FALL), INTAKE_SCHEMAS.keys)
        assertEquals("2", motorVehicle.version)
        assertEquals("2", slipAndFall.version)
        assertEquals(motorVehicle, questionSet(MatterType.PI_MOTOR_VEHICLE, "2"))
        assertNull(questionSet(MatterType.PI_MOTOR_VEHICLE, "3"))
    }

    @Test
    fun `version 1 still accepts the answers stored before version 2`() {
        val v1MotorVehicle = questionSet(MatterType.PI_MOTOR_VEHICLE, "1")!!
        val v1SlipAndFall = questionSet(MatterType.PI_SLIP_AND_FALL, "1")!!

        assertEquals(emptyList<FieldError>(), v1MotorVehicle.errors(motorVehicleAnswersV1()))
        assertEquals(emptyList<FieldError>(), v1SlipAndFall.errors(slipAndFallAnswersV1()))
        assertEquals(
            listOf(
                "answers.opposingParties",
                "answers.occurredOn",
                "answers.narrative",
                "answers.causeOfFall",
                "answers.location",
                "answers.injuries",
            ),
            fields(v1SlipAndFall.errors(emptyMap())),
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["othersInvolved", "outcomeSought", "reportedIncident", "policeDetails"])
    fun `collision questions that version 2 removed are refused`(key: String) {
        val answers = motorVehicleAnswers().apply { put(key, if (key == "othersInvolved") listOf("Someone") else "yes") }
        assertEquals(listOf(FieldError("answers.$key", "is not a question in this form")), motorVehicle.errors(answers))
    }

    @ParameterizedTest
    @ValueSource(strings = ["causeOfFall", "premisesController", "othersInvolved"])
    fun `slip-and-fall questions that version 2 removed are refused`(key: String) {
        val answers = slipAndFallAnswers().apply { put(key, if (key == "othersInvolved") listOf("Someone") else "Ice") }
        assertEquals(listOf(FieldError("answers.$key", "is not a question in this form")), slipAndFall.errors(answers))
    }

    @Test
    fun `vehicles no longer take direction of travel or actions`() {
        val answers = motorVehicleAnswers().apply { put("vehicles", listOf(mapOf("directionOfTravel" to "North", "actions" to "Ran it"))) }
        assertEquals(listOf("answers.vehicles[0].actions", "answers.vehicles[0].directionOfTravel"), fields(motorVehicle.errors(answers)))
    }

    @Test
    fun `valid collision answers pass`() {
        assertEquals(emptyList<FieldError>(), motorVehicle.errors(motorVehicleAnswers()))
    }

    @Test
    fun `valid slip-and-fall answers pass`() {
        assertEquals(emptyList<FieldError>(), slipAndFall.errors(slipAndFallAnswers()))
    }

    @Test
    fun `only the required questions are needed, so opposing parties may be left out`() {
        val minimal =
            mapOf(
                "occurredOn" to "Last week",
                "narrative" to "A description long enough to count.",
                "injuries" to "Sore back",
            )
        assertEquals(emptyList<FieldError>(), motorVehicle.errors(minimal + ("vehicles" to listOf(emptyMap<String, Any>()))))
        assertEquals(emptyList<FieldError>(), slipAndFall.errors(minimal + ("location" to "Front step")))
    }

    @Test
    fun `missing answers object is required`() {
        assertEquals(listOf(FieldError("answers", "is required")), motorVehicle.validate(null))
        assertEquals(listOf(FieldError("answers", "must be an object")), motorVehicle.validate(toNode(listOf("x"))))
    }

    @Test
    fun `every required collision question is reported when missing`() {
        assertEquals(
            listOf("answers.occurredOn", "answers.vehicles", "answers.narrative", "answers.injuries"),
            fields(motorVehicle.errors(emptyMap())),
        )
    }

    @Test
    fun `every required slip-and-fall question is reported when missing`() {
        assertEquals(
            listOf("answers.occurredOn", "answers.narrative", "answers.location", "answers.injuries"),
            fields(slipAndFall.errors(emptyMap())),
        )
    }

    @Test
    fun `blank and null required answers count as missing`() {
        val answers =
            slipAndFallAnswers().apply {
                put("narrative", "   ")
                put("location", null)
            }
        assertEquals(
            listOf(FieldError("answers.narrative", "is required"), FieldError("answers.location", "is required")),
            slipAndFall.errors(answers),
        )
    }

    @Test
    fun `a collision needs at least one vehicle and each vehicle is validated`() {
        val none = motorVehicleAnswers().apply { put("vehicles", emptyList<Any>()) }
        assertEquals(listOf(FieldError("answers.vehicles", "must have at least one entry")), motorVehicle.errors(none))

        val bad =
            motorVehicleAnswers().apply {
                put("vehicles", listOf(mapOf("clientInVehicle" to "maybe"), "a car", mapOf("plate" to "ABC 123")))
            }
        assertEquals(
            listOf(
                FieldError("answers.vehicles[0].clientInVehicle", "must be one of yes, no"),
                FieldError("answers.vehicles[1]", "must be an object"),
                FieldError("answers.vehicles[2].plate", "is not a question in this form"),
            ),
            motorVehicle.errors(bad),
        )
    }

    @Test
    fun `unknown questions are refused, including another sub-type's`() {
        val answers =
            motorVehicleAnswers().apply {
                put("ownerDetails", "Head office")
                put("ssn", "123")
            }
        assertEquals(listOf("answers.ownerDetails", "answers.ssn"), fields(motorVehicle.errors(answers)))
    }

    @Test
    fun `wrong types are reported per field`() {
        val answers =
            slipAndFallAnswers().apply {
                put("narrative", 42)
                put("ownerInfoKnown", "unsure")
                put("opposingParties", listOf("ok", ""))
                put("hazardReported", true)
            }
        assertEquals(
            listOf(
                FieldError("answers.narrative", "must be text"),
                FieldError("answers.ownerInfoKnown", "must be one of yes, no"),
                FieldError("answers.opposingParties[1]", "must be non-empty text"),
                FieldError("answers.hazardReported", "must be one of yes, no, unsure"),
            ),
            slipAndFall.errors(answers),
        )
    }

    @Test
    fun `length and count limits are enforced`() {
        val answers =
            motorVehicleAnswers().apply {
                put("narrative", "Too short")
                put("occurredOn", "x".repeat(SHORT_TEXT + 1))
                put("opposingParties", List(MAX_ITEMS + 1) { "Party $it" })
                put("otherDriverInsurer", "x".repeat(SHORT_TEXT + 1))
            }
        assertEquals(
            listOf(
                FieldError("answers.occurredOn", "must be at most $SHORT_TEXT characters"),
                FieldError("answers.narrative", "must be at least 20 characters"),
                FieldError("answers.opposingParties", "must have at most $MAX_ITEMS entries"),
                FieldError("answers.otherDriverInsurer", "must be at most $SHORT_TEXT characters"),
            ),
            motorVehicle.errors(answers),
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["narrative", "opposingParties", "policeAttended"])
    fun `error messages never echo the submitted value`(key: String) {
        val secret = "Zebulon-secret-value"
        val answers = motorVehicleAnswers().apply { put(key, if (key == "opposingParties") secret else 7) }
        if (key == "narrative") answers[key] = secret.take(5)
        val errors = motorVehicle.errors(answers)
        assertEquals(1, errors.size, errors.toString())
        assertFalse(errors.toString().contains("Zebulon"), errors.toString())
    }

    @Test
    fun `duplicate question keys are a programming error`() {
        val result = runCatching { IntakeSchema(MatterType.PI_SLIP_AND_FALL, "x", listOf(TextQuestion("a"), TextQuestion("a"))) }
        assertEquals(IllegalArgumentException::class, result.exceptionOrNull()!!::class)
    }
}
