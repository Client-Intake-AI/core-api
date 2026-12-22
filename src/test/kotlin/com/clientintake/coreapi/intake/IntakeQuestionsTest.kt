package com.clientintake.coreapi.intake

import com.clientintake.coreapi.error.FieldError
import com.clientintake.coreapi.intake.IntakePayloads.choice
import com.clientintake.coreapi.intake.IntakePayloads.field
import com.clientintake.coreapi.intake.IntakePayloads.motorVehicleAnswers
import com.clientintake.coreapi.intake.IntakePayloads.motorVehicleQuestions
import com.clientintake.coreapi.intake.IntakePayloads.question
import com.clientintake.coreapi.intake.IntakePayloads.slipAndFallAnswers
import com.clientintake.coreapi.intake.IntakePayloads.slipAndFallQuestions
import com.clientintake.coreapi.intake.IntakePayloads.toNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

/** The `questions` snapshot: what the client was shown, checked generically and against the answers (PRI-66). */
class IntakeQuestionsTest {
    private fun check(
        questions: Any?,
        answers: Map<String, Any?> = emptyMap(),
    ) = checkQuestions(questions?.let { toNode(it) }, toNode(answers))

    private fun errors(
        questions: Any?,
        answers: Map<String, Any?> = emptyMap(),
    ) = check(questions, answers).errors

    @Test
    fun `both v2 snapshots are valid and parse in order`() {
        val result = check(motorVehicleQuestions(), motorVehicleAnswers())

        assertEquals(emptyList<FieldError>(), result.errors)
        assertEquals(motorVehicleQuestions().map { it["key"] }, result.questions.map { it.key })
        val vehicles = result.questions.single { it.key == "vehicles" }
        assertEquals("About the collision", vehicles.section)
        assertEquals(listOf("clientInVehicle", "description", "driver"), vehicles.fields!!.map { it.key })
        val police = result.questions.single { it.key == "policeAttended" }
        assertEquals(listOf(QuestionChoice("yes", "Yes"), QuestionChoice("no", "No"), QuestionChoice("unsure", "Not sure")), police.choices)
        assertEquals(emptyList<FieldError>(), errors(slipAndFallQuestions(), slipAndFallAnswers()))
    }

    @Test
    fun `the snapshot may list questions left unanswered`() {
        assertEquals(emptyList<FieldError>(), errors(motorVehicleQuestions(), mapOf("narrative" to "Only this one")))
    }

    @Test
    fun `labels and section names are stored trimmed, and unknown properties are dropped`() {
        val result = check(listOf(question("a", "  Label  ", " Section ") + ("hint" to "ignored")))

        assertEquals(listOf(IntakeQuestion("a", "Label", "Section", "text")), result.questions)
    }

    @Test
    fun `the snapshot is required and is a list of at most 150 questions`() {
        assertEquals(listOf(FieldError("questions", "is required")), errors(null))
        assertEquals(listOf(FieldError("questions", "must be a list")), errors(mapOf("key" to "a")))
        assertEquals(emptyList<FieldError>(), errors(List(MAX_QUESTIONS) { question("q$it", "Label") }))
        assertEquals(
            listOf(FieldError("questions", "must have at most 150 questions")),
            errors(List(MAX_QUESTIONS + 1) { question("q$it", "Label") }),
        )
    }

    @Test
    fun `the snapshot takes at most 200 KB`() {
        val choices = List(100) { choice("value$it", "x".repeat(MAX_QUESTION_LABEL)) }
        assertEquals(
            listOf(FieldError("questions", "must be at most 200 KB")),
            errors(List(5) { question("q$it", "Label", kind = "choice", choices = choices) }),
        )
    }

    @Test
    fun `each entry needs a key, a label, and a kind`() {
        assertEquals(
            listOf(
                FieldError("questions[0]", "must be an object"),
                FieldError("questions[1].key", "is required"),
                FieldError("questions[1].label", "is required"),
                FieldError("questions[1].kind", "must be one of text, textList, choice, choiceSet, group"),
            ),
            errors(listOf("a question", emptyMap<String, Any>())),
        )
    }

    @Test
    fun `keys are letters and digits starting with a letter, and unique`() {
        assertEquals(
            listOf(
                FieldError("questions[0].key", "must match ^[a-zA-Z][a-zA-Z0-9]{0,63}$"),
                FieldError("questions[1].key", "must match ^[a-zA-Z][a-zA-Z0-9]{0,63}$"),
                FieldError("questions[3].key", "is repeated"),
            ),
            errors(listOf(question("my key", "A"), question("x".repeat(65), "B"), question("a", "C"), question("a", "D"))),
        )
    }

    @Test
    fun `labels, section names, and choice values are non-blank text of at most 500 characters`() {
        val tooLong = "x".repeat(MAX_QUESTION_LABEL + 1)
        assertEquals(
            listOf(
                FieldError("questions[0].label", "must not be blank"),
                FieldError("questions[1].label", "must be at most 500 characters"),
                FieldError("questions[2].section", "must not be blank"),
                FieldError("questions[3].section", "must be text"),
                FieldError("questions[4].choices[0].value", "must not be blank"),
                FieldError("questions[4].choices[1].label", "must be at most 500 characters"),
                FieldError("questions[5].fields[0].label", "is required"),
            ),
            errors(
                listOf(
                    question("a", " "),
                    question("b", tooLong),
                    question("c", "C", section = ""),
                    question("d", "D") + ("section" to 7),
                    question("e", "E", kind = "choice", choices = listOf(choice(" ", "Yes"), choice("no", tooLong))),
                    question("f", "F", kind = "group", fields = listOf(mapOf("key" to "driver"))),
                ),
            ),
        )
    }

    @Test
    fun `choices are only for choice questions and fields only for groups, at most 30`() {
        val yes = listOf(choice("yes", "Yes"))
        assertEquals(
            listOf(
                FieldError("questions[0].choices", "is allowed only for choice and choiceSet questions"),
                FieldError("questions[1].fields", "is allowed only for group questions"),
                FieldError("questions[2].fields", "must have at most 30 entries"),
                FieldError("questions[3].fields[1].key", "is repeated"),
                FieldError("questions[4].fields[0].key", "must match ^[a-zA-Z][a-zA-Z0-9]{0,63}$"),
            ),
            errors(
                listOf(
                    question("a", "A", kind = "text", choices = yes),
                    question("b", "B", kind = "choice", choices = yes, fields = listOf(field("x", "X"))),
                    question("c", "C", kind = "group", fields = List(MAX_GROUP_FIELDS + 1) { field("f$it", "F") }),
                    question("d", "D", kind = "group", fields = listOf(field("x", "X"), field("x", "Y"))),
                    question("e", "E", kind = "group", fields = listOf(field("bad key", "X"))),
                ),
            ),
        )
        assertEquals(emptyList<FieldError>(), errors(listOf(question("f", "F", kind = "choiceSet", choices = yes))))
    }

    @Test
    fun `every answered key must be listed`() {
        val questions = motorVehicleQuestions().filter { it["key"] !in setOf("witnesses", "narrative") }
        val answers = motorVehicleAnswers().apply { put("skipped", null) }

        assertEquals(
            listOf(
                FieldError("answers.narrative", "must be listed in questions"),
                FieldError("answers.witnesses", "must be listed in questions"),
            ),
            errors(questions, answers).sortedBy { it.field },
        )
    }

    @Test
    fun `an answer whose entry has other errors isn't also reported as unlisted`() {
        assertEquals(
            listOf(FieldError("questions[0].label", "is required")),
            errors(listOf(mapOf("key" to "details", "kind" to "text")), mapOf("details" to "x")),
        )
    }

    @Test
    fun `listed core fields must have their kind`() {
        assertEquals(
            listOf(
                FieldError("questions[0].kind", "must be textList for this question"),
                FieldError("questions[1].kind", "must be text for this question"),
                FieldError("questions[2].kind", "must be text for this question"),
            ),
            errors(
                listOf(
                    question("opposingParties", "Who", kind = "text"),
                    question("narrative", "What happened", kind = "textList"),
                    question("otherDriverInsurer", "Insurer", kind = "choice"),
                ),
            ),
        )
    }

    @Test
    fun `errors never echo a label`() {
        val secret = "Zebulon secret label"
        val result =
            errors(
                listOf(
                    question("a", secret.repeat(30)),
                    question("b", secret, section = secret.repeat(30)),
                    question("c", secret, kind = secret),
                ),
            )
        assertEquals(3, result.size, result.toString())
        assertFalse(result.toString().contains("Zebulon"), result.toString())
    }

    @Test
    fun `parsed questions keep labels out of toString`() {
        val result = check(listOf(question("a", "Zebulon label", "Zebulon section", "choice", listOf(choice("y", "Zebulon")))))
        assertFalse(result.questions.toString().contains("Zebulon"), result.questions.toString())
    }
}
