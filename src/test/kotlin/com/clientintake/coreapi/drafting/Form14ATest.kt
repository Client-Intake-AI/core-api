package com.clientintake.coreapi.drafting

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.File

/** Synthetic parties and facts only: no real client data in tests or golden files. */
class Form14ATest {
    private val input =
        Form14AInput(
            template = NEGLIGENCE_TEMPLATE,
            plaintiffs = listOf("Alex Example"),
            defendants = listOf("Sam Sample"),
            relief = listOf("General damages in the amount of [AMOUNT TO BE CONFIRMED]", "Costs of this action"),
            materialFacts =
                listOf(
                    "The plaintiff, Alex Example, is an individual residing in [CITY TO BE CONFIRMED], Ontario.",
                    "On or about [DATE TO BE CONFIRMED], the defendant's vehicle struck the plaintiff's vehicle.",
                ),
            placeOfTrial = "Toronto",
            simplified = false,
        )

    private fun text(input: Form14AInput) = renderForm14AText(buildForm14A(input))

    @Test
    fun `heading names the Ontario Superior Court of Justice and the statement of claim`() {
        val doc = buildForm14A(input)

        assertEquals(listOf("ONTARIO", "SUPERIOR COURT OF JUSTICE"), doc.titleBlock.court)
        assertEquals("STATEMENT OF CLAIM", doc.titleBlock.documentTitle)
        assertTrue(text(input).startsWith("ONTARIO\nSUPERIOR COURT OF JUSTICE\n"))
    }

    @Test
    fun `notice to defendant is the standard Form 14A text`() {
        val notice = buildForm14A(input).noticeToDefendant

        assertEquals("TO THE DEFENDANT", notice.heading)
        assertEquals(NOTICE_TO_DEFENDANT_PARAGRAPHS, notice.paragraphs)
        NOTICE_TO_DEFENDANT_PARAGRAPHS.forEach { assertTrue(text(input).contains("\n$it\n")) }
    }

    @Test
    fun `relief is paragraph 1 lettered a b c`() {
        val doc = buildForm14A(input.copy(relief = listOf("First", "Second", "Third")))
        val relief = doc.claim.paragraphs.first()

        assertEquals(1, relief.number)
        assertEquals("THE PLAINTIFF CLAIMS:", relief.text)
        assertEquals(listOf('a' to "First", 'b' to "Second", 'c' to "Third"), relief.items.map { it.letter to it.text })
        assertTrue(renderForm14AText(doc).contains("1.  THE PLAINTIFF CLAIMS:\n\n   (a) First;\n   (b) Second;\n   (c) Third;\n"))
    }

    @Test
    fun `material facts are numbered from paragraph 2 and followed by the statutes paragraph`() {
        val paragraphs = buildForm14A(input).claim.paragraphs

        assertEquals(listOf(1, 2, 3, 4), paragraphs.map { it.number })
        assertEquals(input.materialFacts, paragraphs.subList(1, 3).map { it.text })
        assertEquals(
            "The plaintiff pleads and relies upon the Negligence Act, R.S.O. 1990, c. N.1; " +
                "the Courts of Justice Act, R.S.O. 1990, c. C.43.",
            paragraphs.last().text,
        )
    }

    @Test
    fun `statutes come from the template only`() {
        val statutes =
            buildForm14A(input.copy(template = OCCUPIERS_LIABILITY_TEMPLATE))
                .claim.paragraphs
                .last()
                .text

        OCCUPIERS_LIABILITY_TEMPLATE.statutes.forEach { assertTrue(statutes.contains(it)) }
    }

    @Test
    fun `with no material facts the statutes paragraph is paragraph 2`() {
        assertEquals(listOf(1, 2), buildForm14A(input.copy(materialFacts = emptyList())).claim.paragraphs.map { it.number })
    }

    @Test
    fun `place of trial is stated, with a placeholder when missing`() {
        assertEquals("The plaintiff proposes that this action be tried at Toronto, Ontario.", buildForm14A(input).claim.placeOfTrial)
        assertEquals(
            "The plaintiff proposes that this action be tried at [CITY], Ontario.",
            buildForm14A(input.copy(placeOfTrial = " ")).claim.placeOfTrial,
        )
    }

    @Test
    fun `lawyer block is left unsigned`() {
        val text = text(input)

        assertEquals(SignatureBlock(lawyerFor = "Lawyer for the Plaintiff"), buildForm14A(input).signatureBlock)
        assertTrue(
            text.endsWith(
                "______________________________________\n" +
                    "                                [Lawyer name], LSO #__________\n" +
                    "                                [Firm name and address]\n" +
                    "                                Tel: __________  Fax: __________\n" +
                    "                                Lawyer for the Plaintiff\n",
            ),
        )
    }

    @Test
    fun `the Rule 76 line appears only under the simplified procedure`() {
        assertNull(buildForm14A(input).noticeToDefendant.simplifiedProcedure)
        assertFalse(text(input).contains("RULE 76"))

        assertEquals(RULE_76_LINE, buildForm14A(input.copy(simplified = true)).noticeToDefendant.simplifiedProcedure)
        assertEquals(1, text(input.copy(simplified = true)).split(RULE_76_LINE).size - 1)
    }

    @Test
    fun `one plaintiff and one defendant are singular`() {
        val title = buildForm14A(input).titleBlock

        assertEquals("Plaintiff", title.plaintiffLabel)
        assertEquals("Defendant", title.defendantLabel)
    }

    @Test
    fun `parties become plural when there is more than one`() {
        val doc =
            buildForm14A(input.copy(plaintiffs = listOf("Alex Example", "Jo Example"), defendants = listOf("Sam Sample", "Sample Co.")))

        assertEquals("Plaintiffs", doc.titleBlock.plaintiffLabel)
        assertEquals("Defendants", doc.titleBlock.defendantLabel)
        assertEquals(
            "THE PLAINTIFFS CLAIM:",
            doc.claim.paragraphs
                .first()
                .text,
        )
        assertTrue(
            doc.claim.paragraphs
                .last()
                .text
                .startsWith("The plaintiffs plead and rely upon the "),
        )
        assertTrue(doc.claim.placeOfTrial.startsWith("The plaintiffs propose "))
        assertEquals("Lawyer for the Plaintiffs", doc.signatureBlock.lawyerFor)
    }

    @Test
    fun `every defendant is addressed`() {
        val text = text(input.copy(defendants = listOf("Sam Sample", "Sample Co.")))

        assertTrue(text.contains("TO:     Sam Sample\n        [address]\nAND TO: Sample Co.\n        [address]\n"))
    }

    @Test
    fun `blank parties are dropped and missing parties become placeholders`() {
        val doc = buildForm14A(input.copy(plaintiffs = listOf(" "), defendants = listOf("", " Sam Sample ")))

        assertEquals(listOf(PLAINTIFF_PLACEHOLDER), doc.titleBlock.plaintiffs)
        assertEquals(listOf("Sam Sample"), doc.titleBlock.defendants)
        assertEquals("Defendant", doc.titleBlock.defendantLabel)
        assertEquals(listOf(DEFENDANT_PLACEHOLDER), buildForm14A(input.copy(defendants = emptyList())).noticeToDefendant.recipients)
    }

    @Test
    fun `gap placeholders pass through unchanged`() {
        val text = text(input)

        assertTrue(text.contains("[AMOUNT TO BE CONFIRMED]"))
        assertTrue(text.contains("On or about [DATE TO BE CONFIRMED], the defendant's vehicle"))
    }

    @Test
    fun `relief must have between 1 and 26 items`() {
        assertThrows<IllegalArgumentException> { buildForm14A(input.copy(relief = listOf(" "))) }
        assertThrows<IllegalArgumentException> { buildForm14A(input.copy(relief = (1..27).map { "Item $it" })) }
    }

    @Test
    fun `output is byte for byte identical for identical inputs`() {
        val first = text(input).toByteArray(Charsets.UTF_8)
        val second = text(input.copy(relief = input.relief.toList())).toByteArray(Charsets.UTF_8)

        assertTrue(first.contentEquals(second))
        assertFalse(text(input).contains('\r'))
    }

    @Test
    fun `toString leaves out client data`() {
        assertFalse(buildForm14A(input).toString().contains("Alex"))
        assertFalse(input.toString().contains("Alex"))
    }

    /**
     * Pinned plain-text output. To regenerate after an intended change, run with `UPDATE_GOLDEN=true` and review
     * the diff of `src/test/resources/drafting/form14a/` before committing.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("goldenCases")
    fun `golden file`(
        name: String,
        input: Form14AInput,
    ) {
        val file = File("src/test/resources/drafting/form14a/$name.txt")
        val actual = text(input)
        if (System.getenv("UPDATE_GOLDEN") == "true") file.writeText(actual, Charsets.UTF_8)

        assertEquals(file.readText(Charsets.UTF_8), actual)
    }

    companion object {
        private val MOTOR_VEHICLE_FACTS =
            listOf(
                "The plaintiff, Alex Example, is an individual residing in the City of Toronto, in the Province of Ontario.",
                "The defendant, Sam Sample, is an individual residing in [MUNICIPALITY TO BE CONFIRMED], Ontario, and was " +
                    "at all material times the driver of a motor vehicle.",
                "On or about [DATE TO BE CONFIRMED], the plaintiff was driving northbound on Example Road when the " +
                    "defendant's vehicle entered the intersection against a red light and struck the plaintiff's vehicle.",
                "The collision was caused by the negligence of the defendant, who failed to keep a proper lookout and " +
                    "failed to obey the traffic signal.",
                "As a result of the collision, the plaintiff suffered injuries to the neck and back and has incurred " +
                    "expenses in the amount of [AMOUNT TO BE CONFIRMED].",
            )

        private val SLIP_AND_FALL_FACTS =
            listOf(
                "The plaintiff, Alex Example, is an individual residing in the City of Ottawa, in the Province of Ontario.",
                "The defendant, Sample Grocers Ltd., was at all material times the occupier of the premises at " +
                    "[ADDRESS TO BE CONFIRMED], Ottawa, Ontario.",
                "On or about [DATE TO BE CONFIRMED], the floor of the produce aisle was wet and no warning sign was posted.",
                "The plaintiff slipped on the wet floor and fell. The defendant failed to take such care as was " +
                    "reasonable to see that persons entering the premises were reasonably safe.",
                "As a result of the fall, the plaintiff suffered a fractured wrist.",
            )

        private fun motorVehicle(
            defendants: List<String>,
            simplified: Boolean,
        ) = Form14AInput(
            template = NEGLIGENCE_TEMPLATE,
            plaintiffs = listOf("Alex Example"),
            defendants = defendants,
            relief = NEGLIGENCE_TEMPLATE.standardRelief,
            materialFacts = MOTOR_VEHICLE_FACTS,
            placeOfTrial = "Toronto",
            simplified = simplified,
        )

        private fun slipAndFall(
            defendants: List<String>,
            simplified: Boolean,
        ) = Form14AInput(
            template = OCCUPIERS_LIABILITY_TEMPLATE,
            plaintiffs = listOf("Alex Example"),
            defendants = defendants,
            relief = OCCUPIERS_LIABILITY_TEMPLATE.standardRelief,
            materialFacts = SLIP_AND_FALL_FACTS,
            placeOfTrial = "Ottawa",
            simplified = simplified,
        )

        @JvmStatic
        fun goldenCases() =
            listOf(
                arrayOf("motor-vehicle-one-defendant-standard", motorVehicle(listOf("Sam Sample"), simplified = false)),
                arrayOf("motor-vehicle-one-defendant-rule-76", motorVehicle(listOf("Sam Sample"), simplified = true)),
                arrayOf(
                    "motor-vehicle-two-defendants-rule-76",
                    motorVehicle(listOf("Sam Sample", "Sample Leasing Inc."), simplified = true),
                ),
                arrayOf("slip-and-fall-one-defendant-standard", slipAndFall(listOf("Sample Grocers Ltd."), simplified = false)),
                arrayOf(
                    "slip-and-fall-two-defendants-standard",
                    slipAndFall(listOf("Sample Grocers Ltd.", "Sample Maintenance Corp."), simplified = false),
                ),
                arrayOf(
                    "slip-and-fall-two-defendants-rule-76",
                    slipAndFall(listOf("Sample Grocers Ltd.", "Sample Maintenance Corp."), simplified = true),
                ),
            )
    }
}
