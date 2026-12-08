package com.clientintake.coreapi.evals

import com.clientintake.coreapi.drafting.PROMPT_VERSION
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

/**
 * Selection thresholds (PRI-15), agreed before any model run and recorded in `evals/README.md`. A model must meet all
 * three over every run to be chosen, and the configured production model must meet them for the gate to pass.
 */
object Thresholds {
    const val MAX_INVENTED_FACTS = 0
    const val MIN_SCHEMA_VALID_AFTER_RETRY = 0.95
    const val MIN_GAP_DETECTION = 0.90
}

/** What OpenRouter says about a model's endpoints (saved with the responses, so reports work offline). */
class ModelEndpoints(
    val price: Price?,
    /** Providers serving the model with zero data retention, with whether they use Safety Retention. */
    val zdrProviders: List<ZdrProvider>,
    /** Every provider serving the model. */
    val providers: List<String>,
)

data class ZdrProvider(
    val provider: String,
    val safetyRetention: Boolean,
)

/** One model's results over every fixture and run. */
class ModelSummary(
    val candidate: Candidate,
    val results: List<DraftResult>,
    val endpoints: ModelEndpoints?,
) {
    val drafts = results.size
    private val usable = results.filter { it.checks != null }
    val firstTryValidRate = rate(results.count { it.firstTryValid }, drafts)
    val validAfterRetryRate = rate(results.count { it.validAfterRetry }, drafts)
    val inventedFacts = usable.sumOf { it.checks!!.inventedFacts.size }
    val flaggedForInventedFacts = usable.filter { it.checks!!.inventedFacts.isNotEmpty() }
    val noCaseCitationRate = rate(usable.count { it.checks!!.caseCitations.isEmpty() }, usable.size)
    val statutesInTemplateRate = rate(usable.count { it.checks!!.statuteProblems.isEmpty() }, usable.size)
    private val gapResults = usable.flatMap { it.checks!!.gaps }
    val gapDetectionRate = rate(gapResults.count { it.detected }, gapResults.size)
    val allChecksRate = rate(results.count { it.passes }, drafts)

    /** Share of fixtures with more than one run whose runs all passed or all failed; null with one run each. */
    val consistency: Double? =
        results
            .groupBy { it.fixture.id }
            .values
            .filter { it.size > 1 }
            .takeIf { it.isNotEmpty() }
            ?.let { groups -> rate(groups.count { runs -> runs.map { it.passes }.distinct().size == 1 }, groups.size) }

    /** Mean actual cost per draft (OpenRouter's usage data); free-variant runs cost nothing. */
    val meanCost = results.map { it.cost }.average().orZero()

    /** Mean cost per draft at the paid model's list price, so free-variant runs compare fairly. */
    val listPriceCostPerDraft =
        endpoints?.price?.let { price ->
            results.map { r -> r.attempts.sumOf { price.cost(it.toCompletion().usage) } }.average().orZero()
        }
    val meanLatencyMs = results.map { it.latencyMs }.average().orZero()
    val maxLatencyMs = results.maxOfOrNull { it.latencyMs } ?: 0
    val providersServed = results.flatMap { it.providers }.distinct().sorted()
    val errors = results.filter { it.error != null }

    /** Why the model misses the selection thresholds; empty when it meets them. */
    val thresholdFailures: List<String> =
        buildList {
            if (drafts == 0) add("no results")
            if (inventedFacts > Thresholds.MAX_INVENTED_FACTS) add("$inventedFacts invented facts")
            if (validAfterRetryRate < Thresholds.MIN_SCHEMA_VALID_AFTER_RETRY) add("schema-valid after retry ${pct(validAfterRetryRate)}")
            if (gapDetectionRate < Thresholds.MIN_GAP_DETECTION) add("gap detection ${pct(gapDetectionRate)}")
        }
    val meetsThresholds = thresholdFailures.isEmpty()

    /** Has a zero-data-retention endpoint that doesn't keep flagged prompts (Safety Retention). */
    val hasStrictZdrProvider = endpoints?.zdrProviders?.any { !it.safetyRetention } == true
}

private fun rate(
    count: Int,
    total: Int,
) = if (total == 0) 1.0 else count.toDouble() / total

private fun Double.orZero() = if (isNaN()) 0.0 else this

internal fun pct(rate: Double) = String.format(Locale.ROOT, "%.0f%%", rate * 100)

private fun usd(value: Double?) = value?.let { String.format(Locale.ROOT, "\$%.5f", it) } ?: "n/a"

private fun seconds(ms: Number) = String.format(Locale.ROOT, "%.1fs", ms.toDouble() / 1000)

/**
 * The selection rule: among models meeting every threshold, the cheapest (list price per draft) with a strict ZDR
 * provider. Null when none qualifies. Region and training terms are checked by hand (see the report's data table).
 */
fun selectModel(summaries: List<ModelSummary>): ModelSummary? =
    summaries
        .filter { it.meetsThresholds && it.hasStrictZdrProvider }
        .minByOrNull { it.listPriceCostPerDraft ?: Double.MAX_VALUE }

class ReportContext(
    val date: LocalDate = LocalDate.now(ZoneOffset.UTC),
    /** Spent by the invocation that wrote the report. */
    val spentThisRun: Double,
    val gateModel: String?,
    val responsesDir: String,
)

fun renderReport(
    summaries: List<ModelSummary>,
    ctx: ReportContext,
): String =
    buildString {
        val all = summaries.flatMap { it.results }
        val fixtures = all.map { it.fixture }.distinctBy { it.id }
        appendLine("# Drafting model comparison (${ctx.date})")
        appendLine()
        appendLine(
            "Generated by `./gradlew runEvals` (PRI-15). Prompt version $PROMPT_VERSION; templates " +
                fixtures
                    .map { "${it.template.id} v${it.template.version}" }
                    .distinct()
                    .sorted()
                    .joinToString(", ") + ".",
        )
        appendLine(
            "${fixtures.size} synthetic fixtures; ${all.size} drafts. " +
                "Spent by this invocation: ${usd(ctx.spentThisRun)}; recorded cost of all drafts below: ${usd(all.sumOf { it.cost })}.",
        )
        appendLine()
        appendLine(
            "Thresholds (agreed before running, see `evals/README.md`): invented facts ≤ ${Thresholds.MAX_INVENTED_FACTS}, " +
                "schema-valid after retry ≥ ${pct(
                    Thresholds.MIN_SCHEMA_VALID_AFTER_RETRY,
                )}, gap detection ≥ ${pct(Thresholds.MIN_GAP_DETECTION)}.",
        )
        appendLine()

        appendLine("## Summary")
        appendLine()
        appendLine(
            "| Model | Invented facts | Schema valid, 1st try | Schema valid, after retry | Gap detection | No case citations | " +
                "Statutes in template | All checks | Consistency | Cost/draft (actual) | Cost/draft (list price) | Latency mean / max | " +
                "Served by | Thresholds |",
        )
        appendLine("| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- | --- | --- |")
        summaries.forEach { s ->
            appendLine(
                "| `${s.candidate.id}` | **${s.inventedFacts}** | ${pct(s.firstTryValidRate)} | ${pct(s.validAfterRetryRate)} | " +
                    "${pct(
                        s.gapDetectionRate,
                    )} | ${pct(s.noCaseCitationRate)} | ${pct(s.statutesInTemplateRate)} | ${pct(s.allChecksRate)} | " +
                    "${s.consistency?.let { pct(it) } ?: "n/a (1 run)"} | ${usd(s.meanCost)} | ${usd(s.listPriceCostPerDraft)} | " +
                    "${seconds(
                        s.meanLatencyMs,
                    )} / ${seconds(s.maxLatencyMs)} | ${s.providersServed.joinToString(", ").ifEmpty { "–" }} | " +
                    "${if (s.meetsThresholds) "pass" else "fail: " + s.thresholdFailures.joinToString("; ")} |",
            )
        }
        appendLine()
        appendLine(
            "Drafts per model: " + summaries.joinToString(", ") { "`${it.candidate.id}` ${it.drafts}" } + ". " +
                "Consistency: share of fixtures whose runs all passed or all failed every check.",
        )
        appendLine()

        appendLine("## Outputs flagged for invented facts")
        appendLine()
        val flagged = summaries.flatMap { it.flaggedForInventedFacts }
        if (flagged.isEmpty()) appendLine("None.")
        flagged.forEach { r ->
            appendLine(
                "- `${r.candidate.id}` · `${r.fixture.id}` run ${r.run} · ${r.providers.joinToString(", ")} · " +
                    "`${ctx.responsesDir}/prompt-v$PROMPT_VERSION/${ResponseStore.slug(r.candidate.id)}/${r.fixture.id}/run-${r.run}/`",
            )
            r.checks!!.inventedFacts.forEach { f -> appendLine("  - ${f.kind.name.lowercase()}: \"${f.text}\" in `${f.path}`") }
        }
        appendLine()

        val deadlines = all.filter { it.checks?.limitationDates?.isNotEmpty() == true }
        if (deadlines.isNotEmpty()) {
            appendLine(
                "Limitation deadlines computed from an intake date (not counted as invented; check the arithmetic): " +
                    deadlines.joinToString(
                        "; ",
                    ) { r -> "`${r.candidate.id}` · `${r.fixture.id}` run ${r.run}: ${r.checks!!.limitationDates.joinToString(", ")}" } +
                    ".",
            )
            appendLine()
        }

        appendLine("## Selection")
        appendLine()
        val passing = summaries.filter { it.meetsThresholds }
        appendLine("Meeting every threshold: " + passing.joinToString(", ") { "`${it.candidate.id}`" }.ifEmpty { "none" } + ".")
        val chosen = selectModel(summaries)
        appendLine(
            "Cheapest of those with a strict zero-data-retention provider: " + (chosen?.let { "`${it.candidate.id}`" } ?: "none") + ".",
        )
        appendLine("Counsel reviews the top two models' drafts for 3 fixtures before the choice is final.")
        appendLine()

        appendLine("## Data handling and hosting")
        appendLine()
        appendLine("| Model | ZDR providers on OpenRouter | Other providers | Notes | Self-hosting |")
        appendLine("| --- | --- | --- | --- | --- |")
        summaries.forEach { s ->
            val zdr = s.endpoints?.zdrProviders.orEmpty()
            val zdrText = zdr.joinToString(", ") { it.provider + if (it.safetyRetention) " (Safety Retention)" else "" }.ifEmpty { "none" }
            val others =
                s.endpoints
                    ?.providers
                    .orEmpty()
                    .filter { p -> zdr.none { it.provider == p } }
                    .joinToString(", ")
                    .ifEmpty { "–" }
            appendLine("| `${s.candidate.id}` | $zdrText | $others | ${s.candidate.notes} | ${s.candidate.selfHosting} |")
        }
        appendLine()

        appendLine("## Free variants")
        appendLine()
        val free = all.filter { it.usedFreeVariant }
        if (free.isEmpty()) appendLine("No draft used a `:free` variant.")
        free.groupBy { it.candidate.id }.forEach { (model, rs) ->
            appendLine(
                "- `$model`: runs ${rs.map { it.run }.distinct().sorted().joinToString(", ")} used `${rs.first().candidate.freeId}` " +
                    "(${rs.size} drafts). Free endpoints may log prompts; fixtures are synthetic.",
            )
        }
        appendLine()

        appendLine("## Gap detection misses")
        appendLine()
        val misses = all.filter { r -> r.checks?.gaps?.any { !it.detected } == true }
        if (misses.isEmpty()) appendLine("None.")
        misses.forEach { r ->
            r.checks!!.gaps.filter { !it.detected }.forEach { g ->
                appendLine(
                    "- `${r.candidate.id}` · `${r.fixture.id}` run ${r.run}: ${g.fact} " +
                        "(listed as gap: ${if (g.listedAsGap) "yes" else "no"}; placeholder: ${if (g.hasPlaceholder) "yes" else "no"})",
                )
            }
        }
        appendLine()

        val errors = summaries.flatMap { it.errors }
        if (errors.isNotEmpty()) {
            appendLine("## Errors")
            appendLine()
            errors.forEach { appendLine("- `${it.candidate.id}` · `${it.fixture.id}` run ${it.run}: ${it.error}") }
            appendLine()
        }

        appendLine("## All results")
        appendLine()
        appendLine(
            "| Model ID (served) | Requested | Provider | Prompt | Template | Date | Fixture | Run | Attempts | 1st try | " +
                "After retry | Invented | Gaps | Cost | Latency |",
        )
        appendLine("| --- | --- | --- | --- | --- | --- | --- | --- | ---: | --- | --- | ---: | --- | ---: | ---: |")
        all.forEach { r ->
            val last = r.attempts.lastOrNull()
            val gaps = r.checks?.gaps?.let { g -> "${g.count { it.detected }}/${g.size}" } ?: "–"
            appendLine(
                "| ${last?.servedModel ?: "–"} | ${last?.requestedModel ?: "–"} | ${r.providers.joinToString(", ").ifEmpty { "–" }} | " +
                    "v$PROMPT_VERSION | ${r.fixture.template.id} v${r.fixture.template.version} | " +
                    "${last
                        ?.recordedAt
                        ?.atOffset(
                            ZoneOffset.UTC,
                        )?.toLocalDate() ?: "–"} | ${r.fixture.id} | ${r.run} | ${r.attempts.size} | " +
                    "${yes(r.firstTryValid)} | ${if (r.error != null) r.error else yes(r.validAfterRetry)} | " +
                    "${r.checks?.inventedFacts?.size ?: "–"} | $gaps | ${usd(r.cost)} | ${seconds(r.latencyMs)} |",
            )
        }
        ctx.gateModel?.let { gate ->
            appendLine()
            appendLine("## Gate")
            appendLine()
            val s = summaries.find { it.candidate.id == gate }
            appendLine(
                when {
                    s == null -> "Production model `$gate` was not in this run."
                    s.meetsThresholds -> "Production model `$gate` meets every threshold."
                    else -> "Production model `$gate` FAILS: ${s.thresholdFailures.joinToString("; ")}."
                },
            )
        }
    }

private fun yes(b: Boolean) = if (b) "yes" else "no"
