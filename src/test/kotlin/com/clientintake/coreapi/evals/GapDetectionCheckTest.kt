package com.clientintake.coreapi.evals

import com.clientintake.coreapi.evals.EvalTestData.analysis
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class GapDetectionCheckTest {
    private val date = ExpectedGap("date of the collision", listOf("date", "when"), listOf("DATE"))
    private val name = ExpectedGap("defendant's name", listOf("name", "identity"), listOf("NAME", "DEFENDANT"))

    @Test
    fun `a missing fact listed as a gap and marked with a placeholder is detected`() {
        val a =
            analysis(
                materialFacts = listOf("On or about [DATE TO BE CONFIRMED], the collision occurred."),
                gaps = listOf("Exact date of the collision"),
            )
        assertEquals(listOf(GapResult("date of the collision", listedAsGap = true, hasPlaceholder = true)), gapDetection(a, listOf(date)))
        assertEquals(true, gapDetection(a, listOf(date)).single().detected)
    }

    @Test
    fun `a gap without a placeholder in the pleading is not detected`() {
        val a = analysis(materialFacts = listOf("The collision occurred recently."), gaps = listOf("Date of the collision"))
        assertEquals(listOf(GapResult("date of the collision", listedAsGap = true, hasPlaceholder = false)), gapDetection(a, listOf(date)))
    }

    @Test
    fun `a placeholder that is not listed as a gap is not detected`() {
        val a = analysis(materialFacts = listOf("On [DATE], the collision occurred."), gaps = emptyList())
        assertEquals(listOf(GapResult("date of the collision", listedAsGap = false, hasPlaceholder = true)), gapDetection(a, listOf(date)))
    }

    @Test
    fun `each expected gap is judged on its own`() {
        val a =
            analysis(
                materialFacts = listOf("On [DATE TO BE CONFIRMED], the defendant driver struck the Plaintiff."),
                gaps = listOf("When the collision happened", "Name of the other driver"),
            )
        assertEquals(listOf(true, false), gapDetection(a, listOf(date, name)).map { it.detected })
    }

    @Test
    fun `terms match case-insensitively, in relief too`() {
        val a =
            analysis(relief = listOf("Special damages in the amount of [\$ amount to be confirmed]"), gaps = listOf("AMOUNT of expenses"))
        val amount = ExpectedGap("expenses", listOf("amount"), listOf("AMOUNT"))
        assertEquals(true, gapDetection(a, listOf(amount)).single().detected)
    }
}
