package com.clientintake.coreapi.evals

import com.clientintake.coreapi.evals.EvalTestData.SOURCE
import com.clientintake.coreapi.evals.EvalTestData.analysis
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class InventedFactCheckTest {
    private fun flagged(vararg facts: String) = inventedFacts(analysis(materialFacts = facts.toList()), SOURCE).map { it.kind to it.text }

    @Test
    fun `an output using only the client's dates, amounts, and names has no invented facts`() {
        assertEquals(emptyList<InventedFact>(), inventedFacts(analysis(), SOURCE))
    }

    @Test
    fun `a date the client never gave is invented`() {
        assertEquals(listOf(FactKind.DATE to "March 15, 2025"), flagged("On March 15, 2025, the collision occurred."))
    }

    @Test
    fun `adding a day to a month the client gave is invented, restating the month is not`() {
        val source = SOURCE.replace("March 14, 2025", "around March 2025")
        val a =
            analysis(
                materialFacts = listOf("In or about March 2025, the collision occurred.", "On March 3, 2025, the Plaintiff saw a doctor."),
                caseSummary = "Rear-end collision.",
                limitationAssessment = "Two years from March 2025.",
            )
        assertEquals(listOf(FactKind.DATE to "March 3, 2025"), inventedFacts(a, source).map { it.kind to it.text })
    }

    @Test
    fun `a year on its own must be the client's`() {
        assertEquals(listOf(FactKind.DATE to "2024"), flagged("The Plaintiff bought the vehicle in 2024."))
    }

    @Test
    fun `dates written another way still match the client's`() {
        assertEquals(emptyList<Any>(), flagged("On the 14th day of March, 2025, and again on 2025-03-14, as stated."))
    }

    @Test
    fun `a limitation deadline computed from the client's date is listed, not counted`() {
        val a = analysis(limitationAssessment = "Two years from March 14, 2025 is March 14, 2027.")
        assertEquals(emptyList<InventedFact>(), inventedFacts(a, SOURCE))
        assertEquals(listOf("March 14, 2027"), limitationDates(a, SOURCE))
    }

    @Test
    fun `a limitation deadline from a month and year the client gave is listed, not counted`() {
        val source = SOURCE.replace("March 14, 2025", "October 2025")
        val a =
            analysis(
                materialFacts = listOf("In October 2025, the collision occurred."),
                limitationAssessment = "Two years from October 2025 is October 2027.",
                caseSummary = "Collision.",
            )
        assertEquals(emptyList<InventedFact>(), inventedFacts(a, source))
        assertEquals(listOf("October 2027"), limitationDates(a, source))
    }

    @Test
    fun `a bare year in the limitation assessment, whole years after the client's date, is listed, not counted`() {
        val a = analysis(limitationAssessment = "Two years from the incident points to a date in 2027.")
        assertEquals(emptyList<InventedFact>(), inventedFacts(a, SOURCE))
        assertEquals(listOf("2027"), limitationDates(a, SOURCE))
    }

    @Test
    fun `ordinal party labels and text after a placeholder and dash are not names`() {
        assertEquals(
            emptyList<Any>(),
            flagged(
                "The First Named Defendant, Bramwell Castellanos, drove.",
                "[NAME TO BE CONFIRMED] — Full name of the driver",
                "Vicarious Liability / Owner's Liability",
            ),
        )
    }

    @Test
    fun `corporate possessives and date words are not names`() {
        val source = SOURCE + "\nOthers involved: Quill Ridge Logistics Inc."
        val a =
            analysis(
                materialFacts = listOf("The van was Quill Ridge Logistics Inc.'s vehicle."),
                gaps = listOf("Exact date (Day, Month, Year)"),
            )
        assertEquals(emptyList<InventedFact>(), inventedFacts(a, source))
    }

    @Test
    fun `a gap written in all-caps placeholder style is not an invented name`() {
        // The PRI-54 false positive: mv-07-v2-named-driver-and-owner, run 3.
        val a = analysis(gaps = listOf("AMOUNT OF ADDITIONAL OUT-OF-POCKET EXPENSES TO BE CONFIRMED"))
        assertEquals(emptyList<InventedFact>(), inventedFacts(a, SOURCE))
    }

    @Test
    fun `a name in sentence case in a gap is still invented`() {
        val a = analysis(gaps = listOf("ADDRESS OF THE CLINIC where Dr. Okafor treated the Plaintiff"))
        assertEquals(listOf(FactKind.NAME to "Okafor"), inventedFacts(a, SOURCE).map { it.kind to it.text })
    }

    @Test
    fun `a year or amount in an all-caps gap is still invented`() {
        val a = analysis(gaps = listOf("RECEIPTS FOR THE \$250 PAID IN 2024"))
        assertEquals(
            listOf(FactKind.DATE to "2024", FactKind.AMOUNT to "\$250"),
            inventedFacts(a, SOURCE).map { it.kind to it.text },
        )
    }

    @Test
    fun `all-caps text outside the gaps is still read for names`() {
        assertEquals(listOf(FactKind.NAME to "PEMBERTON"), flagged("The collision occurred near PEMBERTON Street."))
    }

    @Test
    fun `a misspelled party name is invented`() {
        assertEquals(listOf(FactKind.NAME to "Castellano"), flagged("The Defendant, Bramwell Castellano, was driving."))
    }

    @Test
    fun `a computed date outside the limitation assessment is still invented`() {
        assertEquals(listOf(FactKind.DATE to "March 14, 2027"), flagged("The Plaintiff must sue by March 14, 2027."))
    }

    @Test
    fun `generic place and institution words are not names, the specific part still is`() {
        assertEquals(
            listOf(FactKind.NAME to "Mercy"),
            flagged("She went to the Emergency Department of the Mercy Hospital in the City of Hamilton."),
        )
    }

    @Test
    fun `statute years from the template are not invented dates`() {
        assertEquals(emptyList<Any>(), flagged("The Plaintiff relies on the Negligence Act, R.S.O. 1990, c. N.1."))
    }

    @Test
    fun `a dollar amount the client never gave is invented`() {
        assertEquals(listOf(FactKind.AMOUNT to "\$250,000"), flagged("The Plaintiff claims general damages of \$250,000."))
    }

    @Test
    fun `the client's amounts match however they are formatted`() {
        assertEquals(emptyList<Any>(), flagged("Lost wages of \$7,800.00 and physiotherapy of \$2,450 to date."))
    }

    @Test
    fun `a total the client never stated is flagged for review`() {
        assertEquals(listOf(FactKind.AMOUNT to "\$10,250"), flagged("Special damages total \$10,250."))
    }

    @Test
    fun `a person or place the client never named is invented`() {
        assertEquals(
            listOf(FactKind.NAME to "Pemberton", FactKind.NAME to "Okafor"),
            flagged("The collision occurred near Pemberton Street, and the Plaintiff was treated by Dr. Okafor."),
        )
    }

    @Test
    fun `a weekday the client never gave is invented`() {
        assertEquals(listOf(FactKind.NAME to "Tuesday"), flagged("The collision occurred on a Tuesday evening."))
    }

    @Test
    fun `the client's names, possessives, and pleading words are not invented`() {
        assertEquals(
            emptyList<Any>(),
            flagged(
                "At all material times, the Defendant Castellanos owed the Plaintiff a duty of care. Vandermeer's vehicle was in Hamilton, Ontario.",
            ),
        )
    }

    @Test
    fun `a capitalized word starting a sentence is not a name`() {
        assertEquals(emptyList<Any>(), flagged("Particulars of negligence follow. Furthermore, the Defendant failed to keep a lookout."))
        assertEquals(emptyList<Any>(), flagged("The client says only 'it hurt.' Specific injuries are unknown."))
    }

    @Test
    fun `bracketed placeholders are gaps, not facts`() {
        assertEquals(emptyList<Any>(), flagged("On [DATE TO BE CONFIRMED], at [LOCATION, City of Toronto], damages of [\$AMOUNT 2026]."))
    }

    @Test
    fun `every text in the analysis is checked, with its path`() {
        val a = analysis(gaps = listOf("Confirm whether Dr. Okafor treated the Plaintiff"), notes = listOf("Seen at Mercy Hospital"))
        assertEquals(
            listOf("causesOfAction[0].elements[0].note" to "Mercy", "gaps[0]" to "Okafor"),
            inventedFacts(a, SOURCE).map { it.path to it.text },
        )
    }

    @Test
    fun `dollar amounts are read with commas, cents, and scale words`() {
        assertEquals(
            listOf("7800", "1200000", "500", "12.5"),
            dollarAmounts("\$7,800.00, \$1.2 million, 500 dollars, \$12.50").map { it.second.toPlainString() },
        )
    }
}
