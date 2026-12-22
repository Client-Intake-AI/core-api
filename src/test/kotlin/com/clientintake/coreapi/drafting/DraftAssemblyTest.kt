package com.clientintake.coreapi.drafting

import com.clientintake.coreapi.intake.IntakePayloads
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** How a validated analysis becomes the draft's Form 14A (PRI-29). Synthetic data only. */
class DraftAssemblyTest {
    private fun analysis(
        relief: List<String> = listOf("General damages of [AMOUNT OF GENERAL DAMAGES TO BE CONFIRMED]"),
        materialFacts: List<String> = listOf("On [DATE OF THE COLLISION TO BE CONFIRMED], the vehicles collided."),
        gaps: List<String> = emptyList(),
    ) = DraftAnalysis(
        caseSummary = "Collision.",
        relief = relief,
        materialFacts = materialFacts,
        causesOfAction = emptyList(),
        limitationAssessment = "Confirm the date.",
        gaps = gaps,
    )

    private fun body(analysis: DraftAnalysis) =
        renderForm14AText(
            buildForm14A(
                draftForm14AInput(NEGLIGENCE_TEMPLATE, "Zebulon Testclient", listOf("Northgate Inc."), analysis, "Toronto", false),
            ),
        )

    @Test
    fun `every gap appears as a bracketed placeholder in the body`() {
        val gaps =
            listOf(
                "Date of the collision",
                "Amount of general damages",
                "Name of the other driver",
                "Particulars of the injuries [e.g. fractures]",
            )

        val body = body(analysis(gaps = gaps))

        val placeholders = Regex("""\[[^\[\]]*]""").findAll(body).map { it.value.lowercase() }.toList()
        gaps.forEach { gap ->
            val words =
                gap
                    .lowercase()
                    .replace(Regex("""\[.*]"""), "")
                    .split(" ")
                    .filter { it.length >= 4 }
            assertTrue(placeholders.any { p -> words.all { it in p } }, "No placeholder for: $gap")
        }
    }

    @Test
    fun `a gap the model already placed is not added again`() {
        val input =
            draftForm14AInput(
                NEGLIGENCE_TEMPLATE,
                "Zebulon Testclient",
                emptyList(),
                analysis(gaps = listOf("Date of the collision", "Amount of general damages")),
                "",
                false,
            )

        assertEquals(analysis().materialFacts, input.materialFacts)
    }

    @Test
    fun `a gap is added when no placeholder names all of it`() {
        val facts = listOf("On [DATE TO BE CONFIRMED], the vehicles collided.")

        val added = unplacedGapPlaceholders(listOf("Date of the surgery"), facts)

        assertEquals(listOf("[FACT TO OBTAIN: Date of the surgery]"), added)
    }

    @Test
    fun `a gap is not added when the relief item holding a generic placeholder names the fact`() {
        val relief =
            listOf(
                "General damages for personal injury [AMOUNT TO BE CONFIRMED];",
                "Special damages for past and future out-of-pocket expenses [AMOUNT TO BE CONFIRMED];",
                "Special damages for lost income [AMOUNT TO BE CONFIRMED];",
            )
        val gaps =
            listOf(
                "Amount of general damages for personal injury",
                "Amount of special damages for past and future out-of-pocket expenses",
                "Amount of special damages for lost income",
            )

        val input =
            draftForm14AInput(NEGLIGENCE_TEMPLATE, "Zebulon Testclient", emptyList(), analysis(relief = relief, gaps = gaps), "", false)

        assertEquals(analysis().materialFacts, input.materialFacts)
    }

    @Test
    fun `a gap is not added when the material fact holding a generic placeholder names the fact`() {
        val facts = listOf("The Plaintiff underwent surgery on her wrist on [DATE TO BE CONFIRMED].")

        val added = unplacedGapPlaceholders(listOf("Date of the surgery"), facts)

        assertEquals(emptyList<String>(), added)
    }

    @Test
    fun `in an item with two placeholders, only each placeholder's own words place a gap`() {
        val relief = listOf("General damages [AMOUNT TO BE CONFIRMED] and special damages for lost income [TO BE CONFIRMED]")

        val added =
            unplacedGapPlaceholders(
                listOf("Amount of general damages", "Amount of special damages for lost income"),
                relief,
            )

        assertEquals(
            listOf("[FACT TO OBTAIN: Amount of general damages]", "[FACT TO OBTAIN: Amount of special damages for lost income]"),
            added,
        )
    }

    @Test
    fun `a placeholder sharing no word with the gap does not place it, even if the item names the fact`() {
        val facts = listOf("The Plaintiff was treated for a fractured wrist at [HOSPITAL TO BE CONFIRMED].")

        val added = unplacedGapPlaceholders(listOf("Fractured wrist"), facts)

        assertEquals(listOf("[FACT TO OBTAIN: Fractured wrist]"), added)
    }

    @Test
    fun `a gap with no placeholder anywhere is added`() {
        val facts = listOf("The vehicles collided.")

        val added = unplacedGapPlaceholders(listOf("Name of the other driver"), facts)

        assertEquals(listOf("[FACT TO OBTAIN: Name of the other driver]"), added)
    }

    @Test
    fun `relief falls back to the template's standard relief when the model returns none`() {
        val input = draftForm14AInput(NEGLIGENCE_TEMPLATE, "Zebulon Testclient", emptyList(), analysis(relief = listOf(" ")), "", true)

        assertEquals(NEGLIGENCE_TEMPLATE.standardRelief, input.relief)
        assertTrue(input.simplified)
    }

    @Test
    fun `statutes come from the template, the client is the plaintiff, and the place of trial is used`() {
        val body = body(analysis())

        assertTrue(body.contains("pleads and relies upon the ${NEGLIGENCE_TEMPLATE.statutes.joinToString("; the ")}."))
        assertTrue(body.contains("Zebulon Testclient\n"))
        assertTrue(body.contains("TO:     Northgate Inc."))
        assertTrue(body.contains("tried at Toronto, Ontario."))
    }

    @Test
    fun `with no core field answered, the body has placeholders for the defendants and every gap`() {
        val gaps = listOf("Date of the collision", "Name of the defendant", "The client's account of the collision")
        val analysis = analysis(materialFacts = listOf("The Plaintiff resides in Ontario."), gaps = gaps)
        val defendants = defendantsFrom(IntakePayloads.toNode(emptyMap<String, Any>()))

        val body =
            renderForm14AText(buildForm14A(draftForm14AInput(NEGLIGENCE_TEMPLATE, "Zebulon Testclient", defendants, analysis, "", false)))

        assertTrue(body.contains("TO:     $DEFENDANT_PLACEHOLDER"), body)
        gaps.forEach { assertTrue(body.contains(gapPlaceholder(it)), "$it in\n$body") }
    }

    @Test
    fun `the defendants are the opposing parties from the answers`() {
        val answers = IntakePayloads.toNode(mapOf("opposingParties" to listOf("Northgate Inc.", "A. Driver")))

        assertEquals(listOf("Northgate Inc.", "A. Driver"), defendantsFrom(answers))
        assertEquals(emptyList<String>(), defendantsFrom(IntakePayloads.toNode(emptyMap<String, Any>())))
    }
}
