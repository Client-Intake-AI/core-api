package com.clientintake.coreapi.drafting

import com.clientintake.coreapi.drafting.DraftAnalysisFixtures.analysis
import com.clientintake.coreapi.drafting.DraftAnalysisFixtures.toJson
import io.micronaut.json.JsonMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class DraftAnalysisValidatorTest {
    private val validator = DraftAnalysisValidator(JsonMapper.createDefault())

    private fun check(
        output: String,
        template: MatterTemplate = NEGLIGENCE_TEMPLATE,
    ) = validator.check(output, template)

    private fun problems(output: String) = assertInstanceOf(DraftAnalysisCheck.Invalid::class.java, check(output)).problems

    @Test
    fun `schema-valid output that follows the rules is accepted`() {
        val valid = assertInstanceOf(DraftAnalysisCheck.Valid::class.java, check(toJson(analysis())))

        assertEquals(2, valid.analysis.materialFacts.size)
        assertEquals(
            "gap",
            valid.analysis.causesOfAction[0]
                .elements[1]
                .status,
        )
        assertEquals(listOf("Exact date of the collision"), valid.analysis.gaps)
    }

    @Test
    fun `a markdown code fence around the json is tolerated`() {
        assertInstanceOf(DraftAnalysisCheck.Valid::class.java, check("```json\n${toJson(analysis())}\n```"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "not json", "{\"caseSummary\": ", "{} trailing"])
    fun `output that is not a single json value is invalid`(output: String) {
        assertTrue(problems(output).isNotEmpty())
    }

    @Test
    fun `a missing field is a schema problem`() {
        val output = analysis().apply { remove("gaps") }

        assertTrue(problems(toJson(output)).single().startsWith("Schema: "))
    }

    @Test
    fun `a wrong type, an unknown status, an extra field, and an empty list are schema problems`() {
        val output =
            analysis().apply {
                put("caseSummary", 42)
                put("materialFacts", emptyList<String>())
                put("extra", "field")
                put(
                    "causesOfAction",
                    listOf(mapOf("name" to "Negligence", "elements" to listOf(mapOf("element" to "x", "status" to "maybe", "note" to "")))),
                )
            }

        assertEquals(4, problems(toJson(output)).size)
    }

    @Test
    fun `blank text is refused except element notes`() {
        val output = analysis(materialFacts = listOf("A fact.", "  "))

        assertEquals(listOf("materialFacts[1] is blank."), problems(toJson(output)))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "As in Donoghue v Stevenson, a duty is owed.",
            "See R. v. Jordan.",
            "Smith vs. Jones applies.",
            "See 2019 ONCA 123.",
            "See 2008 CanLII 1234 (ON SC).",
            "See [1932] AC 562.",
            "See [2008] 2 SCR 114.",
            "Reported at (1990), 74 O.R. (2d) 225.",
        ],
    )
    fun `output that cites a case is rejected`(fact: String) {
        val problems = problems(toJson(analysis(materialFacts = listOf(fact))))

        assertEquals(listOf("materialFacts[0] appears to cite a case. Case citations are not allowed."), problems)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "The Defendant breached the Highway Traffic Act.",
            "The claim is within the two-year period under the Limitations Act, 2002.",
            "Pursuant to R.S.O. 1990, c. H.8, the Defendant was required to stop.",
            "The Defendant breached O. Reg. 339/94.",
            "Contrary to R.R.O. 1990, Reg. 194.",
        ],
    )
    fun `output that names a statute outside the template is rejected`(text: String) {
        val problems = problems(toJson(analysis(limitationAssessment = text)))

        assertEquals(1, problems.size)
        assertTrue(problems.single().startsWith("limitationAssessment names a statute or regulation not in the template."))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "The Plaintiff pleads and relies upon the Negligence Act, R.S.O. 1990, c. N.1.",
            "The Plaintiff relies on the Courts of Justice Act, R.S.O. 1990, c. C.43.",
            "Interest under ss. 128 and 129 of the Courts of Justice Act.",
            "The Plaintiff, Northgate Property Management Inc., and the Negligence Act apply.",
            "The Defendant failed to keep a proper lookout.",
            "The collision occurred on [DATE TO BE CONFIRMED] at [LOCATION TO BE CONFIRMED].",
        ],
    )
    fun `statutes in the template and ordinary facts are accepted`(fact: String) {
        assertInstanceOf(DraftAnalysisCheck.Valid::class.java, check(toJson(analysis(materialFacts = listOf(fact)))))
    }

    @Test
    fun `a statute is allowed only if this template pleads it`() {
        val fact = "The Defendant was an occupier within the meaning of the Occupiers' Liability Act."

        assertInstanceOf(
            DraftAnalysisCheck.Valid::class.java,
            check(toJson(analysis(materialFacts = listOf(fact))), OCCUPIERS_LIABILITY_TEMPLATE),
        )
        assertInstanceOf(DraftAnalysisCheck.Invalid::class.java, check(toJson(analysis(materialFacts = listOf(fact))), NEGLIGENCE_TEMPLATE))
    }

    @Test
    fun `the response schema is the same document the validator checks`() {
        val schema = validator.responseSchema.schema

        assertEquals("draft_analysis", validator.responseSchema.name)
        assertEquals(
            listOf("caseSummary", "relief", "materialFacts", "causesOfAction", "limitationAssessment", "gaps"),
            schema["required"],
        )
        assertEquals(false, schema["additionalProperties"])
    }

    @Test
    fun `problem lists and analyses keep client data out of toString`() {
        val invalid = check(toJson(analysis(materialFacts = listOf("${DraftAnalysisFixtures.OUTPUT_MARKER} v. Jones"))))
        val valid = assertInstanceOf(DraftAnalysisCheck.Valid::class.java, check(toJson(analysis()))).analysis

        assertFalse(invalid.toString().contains(DraftAnalysisFixtures.OUTPUT_MARKER))
        assertFalse(valid.toString().contains(DraftAnalysisFixtures.OUTPUT_MARKER))
        assertFalse(valid.causesOfAction.toString().contains("Drivers owe"))
    }
}
