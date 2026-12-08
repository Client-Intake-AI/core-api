package com.clientintake.coreapi.evals

import com.clientintake.coreapi.drafting.CauseOfActionAssessment
import com.clientintake.coreapi.drafting.DraftAnalysis
import com.clientintake.coreapi.drafting.ElementAssessment
import com.clientintake.coreapi.drafting.NEGLIGENCE_TEMPLATE

/** Hand-written analyses for checker tests. Synthetic names only. */
object EvalTestData {
    /** What the model was given, in the shape of a real prompt: template text, then client facts. */
    val SOURCE =
        """
        STANDARD TEMPLATE for Negligence:
        Statutes: Negligence Act, R.S.O. 1990, c. N.1; Courts of Justice Act, R.S.O. 1990, c. C.43
        CLIENT FACTS (use only these):
        Plaintiff: Ottilie Vandermeer
        Defendant(s): Bramwell Castellanos
        When it happened: March 14, 2025
        The client's account:
        I was stopped at a red light on Kingsway Avenue in Hamilton, Ontario. A van driven by Bramwell Castellanos hit
        my car. I missed 6 weeks of work, about $7,800 in wages. Physio cost 2450 so far.
        """.trimIndent()

    fun analysis(
        materialFacts: List<String> =
            listOf(
                "The Plaintiff, Ottilie Vandermeer, resides in Hamilton, Ontario.",
                "On or about March 14, 2025, the Plaintiff's vehicle was stopped at a red light on Kingsway Avenue.",
                "The Defendant, Bramwell Castellanos, drove a van into the rear of the Plaintiff's vehicle.",
                "The Plaintiff lost approximately \$7,800 in wages.",
            ),
        relief: List<String> = NEGLIGENCE_TEMPLATE.standardRelief,
        caseSummary: String = "Rear-end collision on March 14, 2025; liability appears supported.",
        limitationAssessment: String = "The claim should be issued within two years of March 14, 2025.",
        // Not empty: Micronaut Serde leaves empty lists out of JSON, and the schema requires `gaps`.
        gaps: List<String> = listOf("Whether the Plaintiff has other expenses"),
        notes: List<String> = listOf("Drivers owe a duty of care to other road users."),
    ) = DraftAnalysis(
        caseSummary = caseSummary,
        relief = relief,
        materialFacts = materialFacts,
        causesOfAction =
            listOf(
                CauseOfActionAssessment("Negligence", notes.map { ElementAssessment("Duty of care", "supported", it) }),
            ),
        limitationAssessment = limitationAssessment,
        gaps = gaps,
    )
}
