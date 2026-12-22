package com.clientintake.coreapi.intake

import com.clientintake.coreapi.error.FieldError
import com.clientintake.coreapi.intake.IntakePayloads.motorVehicleAnswers
import com.clientintake.coreapi.intake.IntakePayloads.slipAndFallAnswers
import com.clientintake.coreapi.intake.IntakePayloads.toNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * The answers: the core fields (CoreFields) by their type and limits when answered, everything else by shape and size
 * only (PRI-66). No answer is required (PRI-69).
 */
class IntakeAnswersTest {
    private fun errors(answers: Map<String, Any?>) = validateAnswers(toNode(answers))

    /** No answers: none is required. */
    private fun minimal(): MutableMap<String, Any?> = mutableMapOf()

    @Test
    fun `both v2 intakes are valid`() {
        assertEquals(emptyList<FieldError>(), errors(motorVehicleAnswers()))
        assertEquals(emptyList<FieldError>(), errors(slipAndFallAnswers()))
    }

    @Test
    fun `no answer is required, core fields included`() {
        assertEquals(emptyList<FieldError>(), errors(minimal()))
        assertEquals(emptyList<FieldError>(), errors(mapOf("otherQuestion" to "An answer to a question that isn't a core field")))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("optionalCoreFieldCases")
    fun `a core field may be absent, null, or blank`(
        name: String,
        key: String,
        value: Any?,
    ) {
        val answers = motorVehicleAnswers().apply { if (value == ABSENT) remove(key) else put(key, value) }
        assertEquals(emptyList<FieldError>(), errors(answers))
    }

    @Test
    fun `a short narrative is accepted`() {
        assertEquals(emptyList<FieldError>(), errors(motorVehicleAnswers().apply { put("narrative", "rear-ended") }))
    }

    @Test
    fun `answers under any name are accepted within the limits`() {
        val answers =
            minimal().apply {
                put("weatherConditions", "Icy")
                put("wasItDark", "yes")
                put("injuredBodyParts", listOf("wrist", "back"))
                put("passengers", listOf(mapOf("name" to "Sam", "seat" to "front"), mapOf("name" to null)))
                put("emptyList", emptyList<Any>())
                put("skipped", null)
                put("x".repeat(64), "longest key")
            }
        assertEquals(emptyList<FieldError>(), errors(answers))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("coreFieldCases")
    fun `an answered core field keeps its type and limits`(
        name: String,
        key: String,
        value: Any?,
        expected: FieldError,
    ) {
        val answers = motorVehicleAnswers().apply { if (value == ABSENT) remove(key) else put(key, value) }
        assertEquals(listOf(expected), errors(answers))
    }

    @Test
    fun `the answers object is required`() {
        assertEquals(listOf(FieldError("answers", "is required")), validateAnswers(null))
        assertEquals(listOf(FieldError("answers", "must be an object")), validateAnswers(toNode(listOf("x"))))
    }

    @Test
    fun `at most 100 answers`() {
        val answers = minimal().apply { repeat(MAX_ANSWERS - size) { put("extra$it", "x") } }
        assertEquals(emptyList<FieldError>(), errors(answers))

        answers["oneTooMany"] = "x"
        assertEquals(listOf(FieldError("answers", "must have at most 100 answers")), errors(answers))
    }

    @Test
    fun `answer names must be letters and digits starting with a letter, and are never echoed`() {
        for (key in listOf("1st", "has space", "dash-ed", "x".repeat(65), "", "Zebulon Secret Name")) {
            val result = errors(minimal().apply { put(key, "x") })
            assertEquals(listOf(FieldError("answers", "every answer name must match ^[a-zA-Z][a-zA-Z0-9]{0,63}$")), result, key)
        }
    }

    @Test
    fun `texts are at most 10,000 characters`() {
        assertEquals(emptyList<FieldError>(), errors(minimal().apply { put("details", "x".repeat(MAX_ANSWER_TEXT)) }))
        assertEquals(
            listOf(FieldError("answers.details", "must be at most 10000 characters")),
            errors(minimal().apply { put("details", "x".repeat(MAX_ANSWER_TEXT + 1)) }),
        )
        assertEquals(
            listOf(FieldError("answers.names[1]", "must be at most 10000 characters")),
            errors(minimal().apply { put("names", listOf("ok", "x".repeat(MAX_ANSWER_TEXT + 1))) }),
        )
        assertEquals(
            listOf(FieldError("answers.vehicles[0].driver", "must be at most 10000 characters")),
            errors(minimal().apply { put("vehicles", listOf(mapOf("driver" to "x".repeat(MAX_ANSWER_TEXT + 1)))) }),
        )
    }

    @Test
    fun `lists have at most 20 entries, all texts`() {
        assertEquals(emptyList<FieldError>(), errors(minimal().apply { put("names", List(MAX_ANSWER_LIST_ITEMS) { "n$it" }) }))
        assertEquals(
            listOf(FieldError("answers.names", "must have at most 20 entries")),
            errors(minimal().apply { put("names", List(MAX_ANSWER_LIST_ITEMS + 1) { "n$it" }) }),
        )
        assertEquals(
            listOf(FieldError("answers.names[1]", "must be text"), FieldError("answers.names[2]", "must be text")),
            errors(minimal().apply { put("names", listOf("ok", 7, listOf("nested"))) }),
        )
    }

    @Test
    fun `groups have at most 10 entries of at most 30 text fields`() {
        val entry = (1..MAX_GROUP_FIELDS).associate { "field$it" to "x" }
        assertEquals(emptyList<FieldError>(), errors(minimal().apply { put("vehicles", List(MAX_GROUP_ENTRIES) { entry }) }))
        assertEquals(
            listOf(FieldError("answers.vehicles", "must have at most 10 entries")),
            errors(minimal().apply { put("vehicles", List(MAX_GROUP_ENTRIES + 1) { entry }) }),
        )
        assertEquals(
            listOf(FieldError("answers.vehicles[1]", "must have at most 30 fields")),
            errors(minimal().apply { put("vehicles", listOf(entry, entry + ("oneTooMany" to "x"))) }),
        )
        assertEquals(
            listOf(FieldError("answers.vehicles[1]", "must be an object")),
            errors(minimal().apply { put("vehicles", listOf(mapOf("driver" to "Me"), "a car")) }),
        )
        assertEquals(
            listOf(FieldError("answers.vehicles[0]", "every field name must match ^[a-zA-Z][a-zA-Z0-9]{0,63}$")),
            errors(minimal().apply { put("vehicles", listOf(mapOf("Zebulon's plate" to "x"))) }),
        )
    }

    @Test
    fun `nothing nests deeper than a group of texts`() {
        val answers =
            minimal().apply {
                put("object", mapOf("a" to "b"))
                put("number", 7)
                put("flag", true)
                put("vehicles", listOf(mapOf("driver" to mapOf("name" to "Me"), "passengers" to listOf("A"), "seats" to 4)))
            }
        assertEquals(
            listOf(
                FieldError("answers.object", "must be text, a list of texts, or a list of groups"),
                FieldError("answers.number", "must be text, a list of texts, or a list of groups"),
                FieldError("answers.flag", "must be text, a list of texts, or a list of groups"),
                FieldError("answers.vehicles[0].driver", "must be text"),
                FieldError("answers.vehicles[0].passengers", "must be text"),
                FieldError("answers.vehicles[0].seats", "must be text"),
            ),
            errors(answers),
        )
    }

    @Test
    fun `the answers take at most 200 KB`() {
        // 25 texts of 9,000 characters: within every other limit, about 225 KB in all.
        val answers = minimal().apply { repeat(25) { put("long$it", "x".repeat(9_000)) } }
        assertEquals(listOf(FieldError("answers", "must be at most 200 KB")), errors(answers))
    }

    @Test
    fun `error messages never echo the submitted value`() {
        val secret = "Zebulon-secret-value"
        val answers =
            motorVehicleAnswers().apply {
                put("narrative", 7)
                put("opposingParties", secret)
                put("occurredOn", secret.repeat(20))
                put("details", secret.repeat(1_000))
                put("names", List(21) { secret })
                put("vehicles", listOf(mapOf("driver" to secret.repeat(1_000))))
            }
        val result = errors(answers)
        assertEquals(6, result.size, result.toString())
        assertFalse(result.toString().contains("Zebulon"), result.toString())
    }

    companion object {
        private const val ABSENT = "<absent>"

        @JvmStatic
        fun optionalCoreFieldCases(): List<Arguments> =
            CoreFields.ALL.flatMap { field ->
                val empty = if (field is TextListQuestion) "empty list" to emptyList<String>() else "blank" to "  "
                listOf("absent" to ABSENT, "null" to null, empty).map { (what, value) ->
                    Arguments.of("${field.key} $what", field.key, value)
                }
            }

        @JvmStatic
        fun coreFieldCases(): List<Arguments> =
            listOf(
                Arguments.of("occurredOn not text", "occurredOn", listOf("May"), FieldError("answers.occurredOn", "must be text")),
                Arguments.of(
                    "occurredOn too long",
                    "occurredOn",
                    "x".repeat(SHORT_TEXT + 1),
                    FieldError("answers.occurredOn", "must be at most 200 characters"),
                ),
                Arguments.of("narrative not text", "narrative", 42, FieldError("answers.narrative", "must be text")),
                Arguments.of(
                    "narrative too long",
                    "narrative",
                    "x".repeat(10_001),
                    FieldError("answers.narrative", "must be at most 10000 characters"),
                ),
                Arguments.of(
                    "opposingParties not a list",
                    "opposingParties",
                    "Northgate",
                    FieldError("answers.opposingParties", "must be a list"),
                ),
                Arguments.of(
                    "opposingParties blank entry",
                    "opposingParties",
                    listOf("ok", ""),
                    FieldError("answers.opposingParties[1]", "must be non-empty text"),
                ),
                Arguments.of(
                    "opposingParties too many",
                    "opposingParties",
                    List(MAX_ITEMS + 1) { "Party $it" },
                    FieldError("answers.opposingParties", "must have at most 10 entries"),
                ),
                Arguments.of(
                    "opposingParties entry too long",
                    "opposingParties",
                    listOf("x".repeat(SHORT_TEXT + 1)),
                    FieldError("answers.opposingParties[0]", "must be at most 200 characters"),
                ),
                Arguments.of(
                    "othersInvolved not a list",
                    "othersInvolved",
                    "Someone",
                    FieldError("answers.othersInvolved", "must be a list"),
                ),
                Arguments.of(
                    "otherDriverInsurer not text",
                    "otherDriverInsurer",
                    listOf("Crestline"),
                    FieldError("answers.otherDriverInsurer", "must be text"),
                ),
                Arguments.of(
                    "otherDriverInsurer too long",
                    "otherDriverInsurer",
                    "x".repeat(SHORT_TEXT + 1),
                    FieldError("answers.otherDriverInsurer", "must be at most 200 characters"),
                ),
                Arguments.of("outcomeSought not text", "outcomeSought", true, FieldError("answers.outcomeSought", "must be text")),
                Arguments.of(
                    "outcomeSought too long",
                    "outcomeSought",
                    "x".repeat(LONG_TEXT + 1),
                    FieldError("answers.outcomeSought", "must be at most 5000 characters"),
                ),
            )
    }
}
