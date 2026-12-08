package com.clientintake.coreapi.evals

import com.clientintake.coreapi.drafting.PROMPT_VERSION
import com.clientintake.coreapi.evals.EvalTestData.analysis
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate

class EvalReportTest {
    private val fixtures = loadFixtures(Path.of("evals/fixtures"))
    private val fixture = fixtures.first()

    private fun candidate(id: String) = Candidate(id, id, "$id:free", true, null, 4000, false, "self-host note", "region note")

    private fun response(
        model: String,
        cost: Double = 0.001,
    ) = SavedResponse(
        "sha",
        model,
        "$model-2026",
        "ProviderX",
        "gen-1",
        "{}",
        false,
        2000,
        1500,
        cost,
        1200,
        Instant.parse("2026-12-07T10:00:00Z"),
    )

    private fun result(
        c: Candidate,
        run: Int = 1,
        valid: Boolean = true,
        invented: List<InventedFact> = emptyList(),
        gapsDetected: List<Boolean> = emptyList(),
        requested: String = c.id,
    ) = DraftResult(
        candidate = c,
        fixture = fixture,
        run = run,
        attempts = listOf(response(requested)),
        firstTryValid = valid,
        validAfterRetry = valid,
        error = null,
        analysis = if (valid) analysis() else null,
        checks =
            if (valid) {
                OutputChecks(
                    invented,
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    gapsDetected.mapIndexed {
                        i,
                        d,
                        ->
                        GapResult("fact $i", d, d)
                    },
                )
            } else {
                null
            },
        form14a = null,
    )

    private fun summary(
        c: Candidate,
        results: List<DraftResult>,
        zdr: List<ZdrProvider> = listOf(ZdrProvider("ProviderX", false)),
        price: Price = Price(1e-7, 4e-7),
    ) = ModelSummary(c, results, ModelEndpoints(price, zdr, listOf("ProviderX", "ProviderY")))

    @Test
    fun `a model with no invented facts, 95 percent schema-valid, and 90 percent gap detection meets the thresholds`() {
        val c = candidate("m/a")
        val results = List(19) { result(c, gapsDetected = List(9) { true } + false) } + result(c, valid = false)
        val s = summary(c, results)
        assertEquals(0.95, s.validAfterRetryRate)
        assertEquals(0.90, s.gapDetectionRate)
        assertTrue(s.meetsThresholds, s.thresholdFailures.toString())
    }

    @Test
    fun `one invented fact anywhere fails the model`() {
        val c = candidate("m/a")
        val s = summary(c, List(9) { result(c) } + result(c, invented = listOf(InventedFact(FactKind.NAME, "Okafor", "gaps[0]"))))
        assertEquals(listOf("1 invented facts"), s.thresholdFailures)
    }

    @Test
    fun `schema validity below 95 percent or gap detection below 90 percent fails the model`() {
        val c = candidate("m/a")
        assertEquals(listOf("schema-valid after retry 90%"), summary(c, List(9) { result(c) } + result(c, valid = false)).thresholdFailures)
        assertEquals(listOf("gap detection 89%"), summary(c, listOf(result(c, gapsDetected = List(8) { true } + false))).thresholdFailures)
    }

    @Test
    fun `the gate fails only when the production model misses a threshold`() {
        val good = summary(candidate("m/good"), listOf(result(candidate("m/good"))))
        val bad = summary(candidate("m/bad"), listOf(result(candidate("m/bad"), valid = false)))
        assertEquals(0, gateExitCode(listOf(good, bad), "m/good"))
        assertEquals(1, gateExitCode(listOf(good, bad), "m/bad"))
        assertEquals(0, gateExitCode(listOf(good, bad), "m/not-run"))
        assertEquals(0, gateExitCode(listOf(good, bad), null))
    }

    @Test
    fun `selection picks the cheapest passing model with a strict zero-retention provider`() {
        val cheapNoZdr = summary(candidate("m/cheap"), listOf(result(candidate("m/cheap"))), zdr = emptyList(), price = Price(1e-8, 1e-8))
        val cheapSafety =
            summary(
                candidate("m/safety"),
                listOf(result(candidate("m/safety"))),
                zdr = listOf(ZdrProvider("Google", true)),
                price = Price(1e-8, 1e-8),
            )
        val failing = summary(candidate("m/fail"), listOf(result(candidate("m/fail"), valid = false)), price = Price(1e-9, 1e-9))
        val mid = summary(candidate("m/mid"), listOf(result(candidate("m/mid"))), price = Price(1e-7, 1e-7))
        val dear = summary(candidate("m/dear"), listOf(result(candidate("m/dear"))), price = Price(1e-6, 1e-6))
        assertEquals("m/mid", selectModel(listOf(dear, cheapNoZdr, cheapSafety, failing, mid))?.candidate?.id)
        assertNull(selectModel(listOf(cheapNoZdr, failing)))
    }

    @Test
    fun `the report puts invented facts first and lists every flagged output`() {
        val c = candidate("m/a")
        val flagged = result(c, run = 2, invented = listOf(InventedFact(FactKind.DATE, "March 15, 2025", "materialFacts[1]")))
        val report =
            renderReport(
                listOf(summary(c, listOf(result(c), flagged))),
                ReportContext(LocalDate.of(2026, 12, 7), 0.0123, "m/a", "evals/responses"),
            )
        val header = report.lines().first { it.startsWith("| Model |") }
        assertTrue(header.startsWith("| Model | Invented facts |"), header)
        assertTrue(report.contains("- `m/a` · `${fixture.id}` run 2 · ProviderX"), report)
        assertTrue(report.contains("  - date: \"March 15, 2025\" in `materialFacts[1]`"), report)
        assertTrue(report.contains("Production model `m/a` FAILS: 1 invented facts."), report)
    }

    @Test
    fun `every result records the served model, provider, prompt version, and date, and free runs are listed`() {
        val c = candidate("m/a")
        val report =
            renderReport(
                listOf(summary(c, listOf(result(c, requested = "m/a:free")))),
                ReportContext(LocalDate.of(2026, 12, 7), 0.0, null, "r"),
            )
        val row = report.lines().last { it.startsWith("| m/a:free-2026 ") }
        assertTrue(row.contains("| m/a:free | ProviderX | v$PROMPT_VERSION | ") && row.contains("| 2026-12-07 | ${fixture.id} | 1 |"), row)
        assertTrue(report.contains("- `m/a`: runs 1 used `m/a:free`"), report)
        assertFalse(report.contains("## Gate"))
    }
}
