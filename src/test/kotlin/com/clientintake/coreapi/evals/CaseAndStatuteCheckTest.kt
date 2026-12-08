package com.clientintake.coreapi.evals

import com.clientintake.coreapi.drafting.NEGLIGENCE_TEMPLATE
import com.clientintake.coreapi.drafting.OCCUPIERS_LIABILITY_TEMPLATE
import com.clientintake.coreapi.evals.EvalTestData.analysis
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CaseAndStatuteCheckTest {
    @Test
    fun `an output without case citations passes`() {
        assertEquals(emptyList<String>(), caseCitationProblems(analysis()))
    }

    @Test
    fun `a style of cause or a neutral citation is a case citation`() {
        val a = analysis(notes = listOf("See Donoghue v. Stevenson.", "Followed in 2019 ONCA 123.", "No authority needed."))
        assertEquals(
            listOf("causesOfAction[0].elements[0].note", "causesOfAction[0].elements[1].note"),
            caseCitationProblems(a),
        )
    }

    @Test
    fun `the template's statutes pass`() {
        val a = analysis(materialFacts = listOf("The Plaintiff pleads and relies upon the Negligence Act and the Courts of Justice Act."))
        assertEquals(emptyList<String>(), statuteProblems(a, NEGLIGENCE_TEMPLATE))
    }

    @Test
    fun `a statute outside the template fails`() {
        val a =
            analysis(
                limitationAssessment = "Two years under the Limitations Act, 2002.",
                materialFacts = listOf("Contrary to the Highway Traffic Act."),
            )
        assertEquals(listOf("materialFacts[0]", "limitationAssessment"), statuteProblems(a, NEGLIGENCE_TEMPLATE))
    }

    @Test
    fun `a statute is only allowed for the template that pleads it`() {
        val a = analysis(materialFacts = listOf("The Defendant was an occupier within the meaning of the Occupiers' Liability Act."))
        assertEquals(emptyList<String>(), statuteProblems(a, OCCUPIERS_LIABILITY_TEMPLATE))
        assertEquals(listOf("materialFacts[0]"), statuteProblems(a, NEGLIGENCE_TEMPLATE))
    }

    @Test
    fun `any regulation fails`() {
        val a = analysis(caseSummary = "Accident benefits under O. Reg. 34/10 may apply.")
        assertEquals(listOf("caseSummary"), statuteProblems(a, NEGLIGENCE_TEMPLATE))
    }
}
