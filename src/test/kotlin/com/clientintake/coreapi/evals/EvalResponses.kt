package com.clientintake.coreapi.evals

import com.clientintake.coreapi.llm.LlmClient
import com.clientintake.coreapi.llm.LlmCompletion
import com.clientintake.coreapi.llm.LlmRequest
import com.clientintake.coreapi.llm.LlmUsage
import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** One saved model response (one attempt), with what's needed to score and cost it without calling again. */
class SavedResponse(
    /** SHA-256 of the request messages: a saved response is reused only for the identical request. */
    val requestSha256: String,
    /** The model ID sent, e.g. a `:free` variant. */
    val requestedModel: String,
    val servedModel: String,
    val provider: String?,
    val generationId: String?,
    val content: String,
    val truncated: Boolean,
    val promptTokens: Long?,
    val completionTokens: Long?,
    /** US dollars as OpenRouter reported it; null when it didn't. */
    val cost: Double?,
    val latencyMs: Long,
    val recordedAt: Instant,
) {
    fun toCompletion() =
        LlmCompletion(content, servedModel, provider, truncated, LlmUsage(promptTokens, completionTokens, cost), generationId)
}

/**
 * Saved responses on disk: `<root>/prompt-v<promptVersion>/<model>/<fixture>/run-<n>/attempt-<k>.json`. Keyed by the
 * candidate's model ID (not the `:free` variant), so a model or prompt version change means new calls.
 */
class ResponseStore(
    val root: Path,
) {
    private val json = JsonMapper.createDefault()

    fun path(
        promptVersion: String,
        model: String,
        fixtureId: String,
        run: Int,
        attempt: Int,
    ): Path =
        root
            .resolve("prompt-v$promptVersion")
            .resolve(slug(model))
            .resolve(fixtureId)
            .resolve("run-$run")
            .resolve("attempt-$attempt.json")

    fun read(path: Path): SavedResponse? {
        if (!path.exists()) return null
        val n = json.readValue(path.readText(), JsonNode::class.java)!!
        return SavedResponse(
            requestSha256 = n.get("requestSha256")!!.stringValue,
            requestedModel = n.get("requestedModel")!!.stringValue,
            servedModel = n.get("servedModel")!!.stringValue,
            provider = n.get("provider")?.takeIf { it.isString }?.stringValue,
            generationId = n.get("generationId")?.takeIf { it.isString }?.stringValue,
            content = n.get("content")!!.stringValue,
            truncated = n.get("truncated")!!.booleanValue,
            promptTokens = n.get("promptTokens")?.takeIf { it.isNumber }?.longValue,
            completionTokens = n.get("completionTokens")?.takeIf { it.isNumber }?.longValue,
            cost = n.get("cost")?.takeIf { it.isNumber }?.doubleValue,
            latencyMs = n.get("latencyMs")!!.longValue,
            recordedAt = Instant.parse(n.get("recordedAt")!!.stringValue),
        )
    }

    fun write(
        path: Path,
        r: SavedResponse,
    ) {
        path.parent.createDirectories()
        val map =
            linkedMapOf(
                "requestSha256" to r.requestSha256,
                "requestedModel" to r.requestedModel,
                "servedModel" to r.servedModel,
                "provider" to r.provider,
                "generationId" to r.generationId,
                "truncated" to r.truncated,
                "promptTokens" to r.promptTokens,
                "completionTokens" to r.completionTokens,
                "cost" to r.cost,
                "latencyMs" to r.latencyMs,
                "recordedAt" to r.recordedAt.toString(),
                "content" to r.content,
            )
        val tmp = Files.createTempFile(path.parent, "attempt", ".tmp")
        tmp.writeText(json.writeValueAsString(map))
        Files.move(tmp, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        fun slug(model: String) = model.replace('/', '_').replace(':', '_')
    }
}

fun requestSha256(request: LlmRequest): String {
    val digest = MessageDigest.getInstance("SHA-256")
    request.messages.forEach {
        digest.update(it.role.wireName.toByteArray())
        digest.update(0)
        digest.update(it.content.toByteArray())
        digest.update(0)
    }
    request.responseSchema?.let { digest.update(it.name.toByteArray()) }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** Raised instead of calling a model when spending has reached the limit. */
class BudgetExceededException(
    spent: Double,
    limit: Double,
) : RuntimeException("Spent \$${"%.4f".format(spent)} of the \$${"%.4f".format(limit)} limit; stopping")

/** Raised in offline mode (report from saved responses only) when a response isn't saved. */
class NotSavedException : RuntimeException("response not saved")

/** Running total of actual spend; every live call checks it first. */
class Budget(
    val limitUsd: Double,
) {
    private var spent = 0.0
    private var calls = 0

    @Synchronized fun spent() = spent

    @Synchronized fun calls() = calls

    @Synchronized fun checkBeforeCall() {
        if (spent >= limitUsd) throw BudgetExceededException(spent, limitUsd)
    }

    @Synchronized fun add(cost: Double) {
        spent += cost
        calls++
    }
}

/**
 * Wraps the PRI-11 client for one (model, fixture, run): attempt k is served from `attempt-k.json` when saved for the
 * same request, otherwise sent to [live] (null in offline mode) and saved. Not thread-safe: one per draft.
 */
class RecordingLlmClient(
    private val store: ResponseStore,
    private val live: LlmClient?,
    private val requestedModel: String,
    private val pathFor: (attempt: Int) -> Path,
    private val budget: Budget,
    /** Cost from token counts and list prices, for responses that don't report one. */
    private val estimateCost: (LlmUsage?) -> Double,
    /** OpenRouter's recorded cost for a generation, for providers that leave usage out of the response. */
    private val lookupCost: (generationId: String) -> Double? = { null },
) : LlmClient {
    private var attempt = 0

    /** The responses this draft used, in attempt order. */
    val used = mutableListOf<SavedResponse>()

    /** How many attempts were sent to the model (not served from disk). */
    var liveCalls = 0
        private set

    override fun complete(request: LlmRequest): LlmCompletion {
        attempt++
        val path = pathFor(attempt)
        val sha = requestSha256(request)
        store.read(path)?.takeIf { it.requestSha256 == sha }?.let { saved ->
            val withCost = if (live != null) backfillCost(path, saved) else saved
            used += withCost
            return withCost.toCompletion()
        }
        val client = live ?: throw NotSavedException()
        budget.checkBeforeCall()
        val started = System.nanoTime()
        val completion = client.complete(request)
        val latencyMs = (System.nanoTime() - started) / 1_000_000
        val usage = completion.usage
        val cost = usage?.cost ?: completion.generationId?.let(lookupCost)
        val saved =
            SavedResponse(
                requestSha256 = sha,
                requestedModel = requestedModel,
                servedModel = completion.model,
                provider = completion.provider,
                generationId = completion.generationId,
                content = completion.content,
                truncated = completion.truncated,
                promptTokens = usage?.promptTokens,
                completionTokens = usage?.completionTokens,
                cost = cost,
                latencyMs = latencyMs,
                recordedAt = Instant.now(),
            )
        store.write(path, saved)
        budget.add(cost ?: estimateCost(usage))
        liveCalls++
        used += saved
        return completion
    }

    /** A saved response without a cost gets OpenRouter's recorded cost, when it has one by now. */
    private fun backfillCost(
        path: Path,
        saved: SavedResponse,
    ): SavedResponse {
        if (saved.cost != null || saved.generationId == null) return saved
        val cost = lookupCost(saved.generationId) ?: return saved
        val updated =
            SavedResponse(
                saved.requestSha256,
                saved.requestedModel,
                saved.servedModel,
                saved.provider,
                saved.generationId,
                saved.content,
                saved.truncated,
                saved.promptTokens,
                saved.completionTokens,
                cost,
                saved.latencyMs,
                saved.recordedAt,
            )
        store.write(path, updated)
        return updated
    }
}
