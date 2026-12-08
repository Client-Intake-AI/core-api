package com.clientintake.coreapi.evals

import com.clientintake.coreapi.drafting.DraftAnalysisValidator
import com.clientintake.coreapi.drafting.PROMPT_VERSION
import com.clientintake.coreapi.drafting.buildDraftPrompt
import com.clientintake.coreapi.llm.LlmClient
import com.clientintake.coreapi.llm.LlmSettings
import com.clientintake.coreapi.llm.OpenAiCompatibleLlmClient
import io.micronaut.http.client.DefaultHttpClientConfiguration
import io.micronaut.http.client.HttpClient
import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

/*
 * `./gradlew runEvals --args="..."`: runs the drafting eval suite against OpenRouter models and writes the comparison
 * report (PRI-15). See evals/README.md. Never prints the API key or any model output.
 *
 * Exit codes: 0 done; 1 the production model fails a threshold (the regression gate); 2 bad arguments or config;
 * 3 the cost estimate or actual spend passed --max-cost-usd.
 */

private const val USAGE = """Usage: ./gradlew runEvals --args="[options]"
  --candidates a,b      Model IDs from evals/models.json (default: every non-reserve candidate).
                        'production' means the configured production model, with its production settings.
  --fixtures a,b        Fixture IDs (default: all in evals/fixtures).
  --runs 1-3            Run numbers (default 1-3). Saved runs are reused; only missing ones call the model.
  --free                Use each candidate's :free variant where it has one.
  --max-cost-usd 3      Abort if the estimate is higher, and stop once actual spend reaches it (default 3).
  --expected-output-tokens 2500   Output tokens per call, for the estimate (default 2500).
  --offline             No model calls: score and report saved responses only.
  --report PATH         Where to write the Markdown report (default build/evals/report.md).
  --gate MODEL          Model whose thresholds decide the exit code (default: the production model).
  --golden a,b          Write these models' run-1 Form 14A drafts to evals/golden/pending-review/.
  --golden-fixtures a,b Which fixtures to write golden drafts for (default: the first 3).
  --models PATH / --fixtures-dir PATH / --responses PATH   Override the evals/ locations."""

class EvalOptions(
    val modelsFile: Path,
    val fixturesDir: Path,
    val responsesDir: Path,
    val reportPath: Path,
    val candidates: List<String>?,
    val fixtures: List<String>?,
    val runs: IntRange,
    val free: Boolean,
    val maxCostUsd: Double,
    val expectedOutputTokens: Int,
    val offline: Boolean,
    val gate: String?,
    val goldenModels: List<String>,
    val goldenFixtures: List<String>?,
)

class UsageException(
    message: String,
) : RuntimeException(message)

fun parseOptions(args: List<String>): EvalOptions {
    if ("--help" in args) throw UsageException("Drafting evals (PRI-15). See evals/README.md.")
    val values = mutableMapOf<String, String>()
    val flags = mutableSetOf<String>()
    var i = 0
    while (i < args.size) {
        val arg = args[i]
        if (!arg.startsWith("--")) throw UsageException("Unexpected argument: $arg")
        val (key, inline) = arg.removePrefix("--").split("=", limit = 2).let { it[0] to it.getOrNull(1) }
        when {
            key in setOf("free", "offline") -> flags += key
            inline != null -> values[key] = inline
            i + 1 < args.size -> values[key] = args[++i]
            else -> throw UsageException("--$key needs a value")
        }
        i++
    }
    val known =
        setOf(
            "candidates",
            "fixtures",
            "runs",
            "max-cost-usd",
            "expected-output-tokens",
            "report",
            "gate",
            "golden",
            "golden-fixtures",
            "models",
            "fixtures-dir",
            "responses",
        )
    (values.keys - known).firstOrNull()?.let { throw UsageException("Unknown option --$it") }

    fun list(key: String) = values[key]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
    val runs =
        values["runs"]?.let { r ->
            val parts = r.split('-').map { it.trim().toIntOrNull() ?: throw UsageException("--runs must look like 1 or 1-3") }
            if (parts.size == 1) parts[0]..parts[0] else parts[0]..parts[1]
        } ?: 1..3
    if (runs.first < 1 || runs.isEmpty()) throw UsageException("--runs must be 1 or more")
    return EvalOptions(
        modelsFile = Path.of(values["models"] ?: "evals/models.json"),
        fixturesDir = Path.of(values["fixtures-dir"] ?: "evals/fixtures"),
        responsesDir = Path.of(values["responses"] ?: "evals/responses"),
        reportPath = Path.of(values["report"] ?: "build/evals/report.md"),
        candidates = list("candidates"),
        fixtures = list("fixtures"),
        runs = runs,
        free = "free" in flags,
        maxCostUsd = values["max-cost-usd"]?.toDoubleOrNull() ?: 3.0,
        expectedOutputTokens = values["expected-output-tokens"]?.toIntOrNull() ?: 2500,
        offline = "offline" in flags,
        gate = values["gate"],
        goldenModels = list("golden").orEmpty(),
        goldenFixtures = list("golden-fixtures"),
    )
}

// --- Production settings ---------------------------------------------------------------------------------------

private val PROPERTIES = Path.of("src/main/resources/application.properties")

/** A setting as production resolves it: the env var if set and not blank, else the default in application.properties. */
internal fun productionSetting(
    property: String,
    env: String,
    properties: String = PROPERTIES.readText(),
    environment: Map<String, String> = System.getenv(),
): String? {
    environment[env]?.takeIf { it.isNotBlank() }?.let { return it.trim() }
    val line = Regex("""^${Regex.escape(property)}=\$\{${Regex.escape(env)}:(.*)}\s*$""", RegexOption.MULTILINE).find(properties)
    return line
        ?.groupValues
        ?.get(1)
        ?.trim()
        ?.removeSurrounding("`")
        ?.ifEmpty { null }
}

/** The model production would use, with production's settings, so the gate tests what production runs. */
internal fun productionCandidate(catalog: List<Candidate>): Candidate? {
    val model = productionSetting("llm.model", "LLM_MODEL") ?: return null
    val known = catalog.find { it.id == model }
    return Candidate(
        id = model,
        label = known?.label ?: model,
        freeId = null,
        structuredOutput = productionSetting("llm.structured-output", "LLM_STRUCTURED_OUTPUT")?.toBoolean() ?: true,
        reasoningEffort = productionSetting("llm.reasoning-effort", "LLM_REASONING_EFFORT"),
        maxTokens = productionSetting("llm.max-tokens", "LLM_MAX_TOKENS")?.toIntOrNull() ?: 8000,
        reserve = false,
        selfHosting = known?.selfHosting ?: "",
        notes = known?.notes ?: "",
    )
}

// --- OpenRouter catalog ----------------------------------------------------------------------------------------

private val json = JsonMapper.createDefault()

private fun getJson(url: String): JsonNode {
    val http =
        java.net.http.HttpClient
            .newHttpClient()
    val response =
        http.send(
            HttpRequest
                .newBuilder(URI(url))
                .timeout(Duration.ofSeconds(60))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
    check(response.statusCode() == 200) { "GET $url returned ${response.statusCode()}" }
    return json.readValue(response.body(), JsonNode::class.java)!!
}

private fun JsonNode.str(field: String) = get(field)?.takeIf { it.isString }?.stringValue

/** Prices for every model on OpenRouter, and the endpoints of [models]. Saved so offline reports can use them. */
private fun fetchCatalog(
    baseUrl: String,
    models: List<String>,
): Pair<Map<String, Price>, Map<String, ModelEndpoints>> {
    val prices =
        getJson("$baseUrl/models")
            .get("data")!!
            .values()
            .mapNotNull { m ->
                val p = m.get("pricing") ?: return@mapNotNull null
                val prompt = p.str("prompt")?.toDoubleOrNull()
                val completion = p.str("completion")?.toDoubleOrNull()
                if (prompt == null || completion == null) null else m.str("id")!! to Price(prompt, completion)
            }.toMap()
    val zdr = getJson("$baseUrl/endpoints/zdr").get("data")!!.values().toList()
    val endpoints =
        models.associateWith { id ->
            val all =
                getJson("$baseUrl/models/$id/endpoints")
                    .get("data")
                    ?.get("endpoints")
                    ?.values()
                    ?.toList()
                    .orEmpty()
            ModelEndpoints(
                price = prices[id],
                zdrProviders =
                    zdr
                        .filter { it.str("model_id") == id }
                        .map { ZdrProvider(it.str("provider_name")!!, it.get("safety_retention")?.booleanValue ?: false) }
                        .distinct(),
                providers = all.mapNotNull { it.str("provider_name") }.distinct(),
            )
        }
    return prices to endpoints
}

private fun saveCatalog(
    path: Path,
    endpoints: Map<String, ModelEndpoints>,
) {
    path.parent.createDirectories()
    val existing = loadCatalog(path).toMutableMap()
    existing.putAll(endpoints)
    val map =
        mapOf(
            "fetchedAt" to Instant.now().toString(),
            "models" to
                existing.mapValues { (_, e) ->
                    mapOf(
                        "price" to e.price?.let { mapOf("prompt" to it.prompt, "completion" to it.completion) },
                        "zdrProviders" to e.zdrProviders.map { mapOf("provider" to it.provider, "safetyRetention" to it.safetyRetention) },
                        "providers" to e.providers,
                    )
                },
        )
    path.writeText(json.writeValueAsString(map))
}

private fun loadCatalog(path: Path): Map<String, ModelEndpoints> {
    if (!path.exists()) return emptyMap()
    val models = json.readValue(path.readText(), JsonNode::class.java)!!.get("models") ?: return emptyMap()
    return models.entries().associate { (id, e) ->
        val price =
            e
                .get(
                    "price",
                )?.takeIf { it.isObject }
                ?.let { Price(it.get("prompt")!!.doubleValue, it.get("completion")!!.doubleValue) }
        id to
            ModelEndpoints(
                price = price,
                zdrProviders =
                    e
                        .get(
                            "zdrProviders",
                        )!!
                        .values()
                        .map { ZdrProvider(it.str("provider")!!, it.get("safetyRetention")!!.booleanValue) },
                providers = e.get("providers")!!.values().map { it.stringValue },
            )
    }
}

/**
 * OpenRouter's recorded cost for a generation (`GET /generation`), for providers that leave usage out of the
 * response. It can lag the response by a few seconds. The key goes only in the Authorization header.
 */
private fun generationCost(
    baseUrl: String,
    apiKey: String,
    generationId: String,
): Double? {
    val http =
        java.net.http.HttpClient
            .newHttpClient()
    repeat(4) { attempt ->
        if (attempt > 0) Thread.sleep(3_000L * attempt)
        val request =
            HttpRequest
                .newBuilder(URI("$baseUrl/generation?id=${java.net.URLEncoder.encode(generationId, Charsets.UTF_8)}"))
                .header("Authorization", "Bearer $apiKey")
                .timeout(Duration.ofSeconds(30))
                .GET()
                .build()
        val response = runCatching { http.send(request, HttpResponse.BodyHandlers.ofString()) }.getOrNull() ?: return@repeat
        if (response.statusCode() == 200) {
            val cost = json.readValue(response.body(), JsonNode::class.java)?.get("data")?.get("total_cost")
            if (cost != null && cost.isNumber) return cost.doubleValue
        }
    }
    return null
}

// --- Main ------------------------------------------------------------------------------------------------------

fun main(args: Array<String>) {
    val code =
        try {
            runEvals(parseOptions(args.toList()))
        } catch (e: UsageException) {
            System.err.println(e.message)
            System.err.println(USAGE)
            2
        }
    exitProcess(code)
}

private fun fmt(value: Double) = String.format(Locale.ROOT, "\$%.4f", value)

fun runEvals(options: EvalOptions): Int {
    val catalog = loadCandidates(options.modelsFile)
    val candidates =
        options.candidates?.map { id ->
            if (id == "production") {
                productionCandidate(catalog) ?: throw UsageException("No production model: LLM_MODEL and its default are empty")
            } else {
                catalog.find { it.id == id } ?: throw UsageException("Unknown candidate $id (add it to ${options.modelsFile})")
            }
        } ?: catalog.filter { !it.reserve }
    val fixtures =
        loadFixtures(options.fixturesDir).let { all ->
            options.fixtures?.map { id -> all.find { it.id == id } ?: throw UsageException("Unknown fixture $id") } ?: all
        }
    val baseUrl = (System.getenv("LLM_BASE_URL")?.takeIf { it.isNotBlank() } ?: "https://openrouter.ai/api/v1").trimEnd('/')
    val apiKey = System.getenv("LLM_API_KEY")?.takeIf { it.isNotBlank() }
    if (!options.offline && apiKey == null) throw UsageException("LLM_API_KEY is not set (load .env: set -a && . ./.env && set +a)")
    if (!options.offline && !LlmSettings(baseUrl, null, "x", 1, true, emptyList(), false).isOpenRouter) {
        throw UsageException("Live runs need OpenRouter (prices and the budget guard come from it); LLM_BASE_URL is $baseUrl")
    }

    val store = ResponseStore(options.responsesDir)
    val catalogPath = options.responsesDir.resolve("openrouter-metadata.json")
    val prices: Map<String, Price>
    val endpoints: Map<String, ModelEndpoints>
    if (options.offline) {
        endpoints = loadCatalog(catalogPath)
        prices = endpoints.mapNotNull { (id, e) -> e.price?.let { id to it } }.toMap()
    } else {
        val (allPrices, fetched) = fetchCatalog(baseUrl, candidates.map { it.id })
        prices = allPrices
        endpoints = loadCatalog(catalogPath) + fetched
        saveCatalog(catalogPath, fetched)
    }

    val budget = Budget(options.maxCostUsd)
    val validator = DraftAnalysisValidator(JsonMapper.createDefault())
    val httpClients = ConcurrentHashMap<String, HttpClient>()
    val live: (String, Candidate) -> LlmClient? = { requested, candidate ->
        if (options.offline) {
            null
        } else {
            val http =
                httpClients.computeIfAbsent(requested) {
                    HttpClient.create(
                        URI(baseUrl).toURL(),
                        DefaultHttpClientConfiguration().apply { setReadTimeout(Duration.ofSeconds(240)) },
                    )
                }
            // Synthetic fixtures only: zero data retention off and providers unpinned, here and nowhere else.
            val settings =
                LlmSettings(
                    baseUrl = baseUrl,
                    apiKey = apiKey,
                    model = requested,
                    maxTokens = candidate.maxTokens,
                    structuredOutput = candidate.structuredOutput,
                    providers = emptyList(),
                    requireZdr = false,
                    reasoningEffort = candidate.reasoningEffort,
                )
            OpenAiCompatibleLlmClient(settings, http, baseUrl, JsonMapper.createDefault())
        }
    }
    val lookupCost: (String) -> Double? = { id -> if (options.offline || apiKey == null) null else generationCost(baseUrl, apiKey, id) }
    val runner = EvalRunner(store, budget, validator, live, prices, lookupCost = lookupCost)

    if (!options.offline) {
        val estimate = estimate(runner, candidates, fixtures, options, prices)
        if (estimate > options.maxCostUsd) {
            println("Estimated cost ${fmt(estimate)} is over --max-cost-usd ${options.maxCostUsd}; not running.")
            return 3
        }
    }

    val results = ConcurrentHashMap<String, MutableList<DraftResult>>()
    var budgetStop: BudgetExceededException? = null
    val pool = Executors.newFixedThreadPool(candidates.size.coerceAtLeast(1))
    try {
        candidates
            .map { candidate ->
                pool.submit(
                    Runnable {
                        // One model's drafts in sequence: free variants are rate limited per model.
                        for (run in options.runs) {
                            for (fixture in fixtures) {
                                val r = runner.runDraft(candidate, fixture, run, options.free)
                                results.computeIfAbsent(candidate.id) { mutableListOf() } += r
                                println(progressLine(r))
                            }
                        }
                    },
                )
            }.forEach {
                try {
                    it.get()
                } catch (e: java.util.concurrent.ExecutionException) {
                    budgetStop = e.cause as? BudgetExceededException ?: throw e
                }
            }
    } finally {
        pool.shutdownNow()
        httpClients.values.forEach { it.close() }
    }

    val summaries =
        candidates.map { c ->
            // Offline, a draft that was never run isn't a result (e.g. runs 2-3 of a model that didn't reach round 2).
            val rs = results[c.id].orEmpty().filter { it.error != "not_saved" }.sortedWith(compareBy({ it.run }, { it.fixture.id }))
            ModelSummary(c, rs, endpoints[c.id])
        }
    summaries.flatMap { it.results }.filter { it.form14a != null }.forEach { r ->
        store.path(PROMPT_VERSION, r.candidate.id, r.fixture.id, r.run, 1).resolveSibling("form14a.txt").writeText(r.form14a!!)
    }
    writeGolden(options, summaries, fixtures)

    val gate = options.gate ?: productionSetting("llm.model", "LLM_MODEL")
    val report =
        renderReport(
            summaries,
            ReportContext(spentThisRun = budget.spent(), gateModel = gate, responsesDir = options.responsesDir.toString()),
        )
    options.reportPath
        .toAbsolutePath()
        .parent
        .createDirectories()
    options.reportPath.writeText(report)
    println("Report: ${options.reportPath}  ·  live calls: ${budget.calls()}  ·  spent: ${fmt(budget.spent())}")
    summaries.forEach { s ->
        println(
            "  ${s.candidate.id}: invented=${s.inventedFacts} schema1st=${pct(s.firstTryValidRate)} " +
                "schemaRetry=${pct(s.validAfterRetryRate)} gaps=${pct(s.gapDetectionRate)} all=${pct(s.allChecksRate)} " +
                (if (s.meetsThresholds) "PASS" else "FAIL (${s.thresholdFailures.joinToString("; ")})"),
        )
    }

    budgetStop?.let {
        println(it.message)
        return 3
    }
    return gateExitCode(summaries, gate).also { if (it != 0) println("Gate: production model $gate fails its thresholds") }
}

/** 1 when [gate] (the production model) was evaluated and misses a threshold, so CI can use the run as a gate. */
fun gateExitCode(
    summaries: List<ModelSummary>,
    gate: String?,
): Int = if (summaries.any { it.candidate.id == gate && !it.meetsThresholds }) 1 else 0

private fun progressLine(r: DraftResult) =
    "${r.candidate.id} ${r.fixture.id} run ${r.run}: " +
        (r.error ?: if (r.validAfterRetry) "valid" else "invalid_output") +
        " attempts=${r.attempts.size} invented=${r.checks?.inventedFacts?.size ?: "-"} " +
        "provider=${r.providers.joinToString("+").ifEmpty { "-" }} cost=${fmt(r.cost)} latency=${r.latencyMs}ms"

/** Prints the estimate per candidate and returns the total (first attempts only; retries come out of the margin). */
private fun estimate(
    runner: EvalRunner,
    candidates: List<Candidate>,
    fixtures: List<EvalFixture>,
    options: EvalOptions,
    prices: Map<String, Price>,
): Double {
    // ~4 characters per token for English, plus the schema sent as response_format.
    val promptTokens = fixtures.map { f -> buildDraftPrompt(f.intake, f.template).sumOf { it.content.length } / 4 + 600 }.average()
    println(
        "Estimate (current OpenRouter prices; ~${promptTokens.toInt()} prompt + ${options.expectedOutputTokens} output tokens per call):",
    )
    var total = 0.0
    candidates.forEach { c ->
        val requested = if (options.free && c.freeId != null) c.freeId else c.id
        val calls = runner.unsavedFirstAttempts(c, fixtures, options.runs)
        val price = prices[requested]
        val perCall = price?.let { promptTokens * it.prompt + options.expectedOutputTokens * it.completion }
        val cost = calls * (perCall ?: 0.0)
        total += cost
        println(
            String.format(
                Locale.ROOT,
                "  %-45s %3d calls × %s = %s  (in \$%.3f/M, out \$%.3f/M)",
                requested,
                calls,
                perCall?.let { fmt(it) } ?: "unknown price",
                fmt(cost),
                (price?.prompt ?: 0.0) * 1e6,
                (price?.completion ?: 0.0) * 1e6,
            ),
        )
        if (price == null && calls > 0) throw UsageException("No OpenRouter price for $requested; is the ID right?")
    }
    println("  Total ${fmt(total)} (every call retried: ~${fmt(total * 2.2)}); limit ${fmt(options.maxCostUsd)}")
    return total
}

private fun writeGolden(
    options: EvalOptions,
    summaries: List<ModelSummary>,
    fixtures: List<EvalFixture>,
) {
    if (options.goldenModels.isEmpty()) return
    val goldenFixtures = options.goldenFixtures ?: fixtures.take(3).map { it.id }
    val dir =
        options.fixturesDir
            .toAbsolutePath()
            .parent
            .resolve("golden/pending-review")
    options.goldenModels.forEach { model ->
        summaries.find { it.candidate.id == model }?.results?.filter { it.run == 1 && it.fixture.id in goldenFixtures }?.forEach { r ->
            val form = r.form14a ?: return@forEach
            val path = dir.resolve(ResponseStore.slug(model)).resolve("${r.fixture.id}.txt")
            path.parent.createDirectories()
            path.writeText(
                "PENDING COUNSEL REVIEW. Model ${r.attempts.last().servedModel} (${r.providers.joinToString(
                    ", ",
                )}), prompt v$PROMPT_VERSION, " +
                    "template ${r.fixture.template.id} v${r.fixture.template.version}, fixture ${r.fixture.id}, run 1, " +
                    "${r.attempts.last().recordedAt}.\n\n$form",
            )
        }
    }
}
