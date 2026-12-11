package com.clientintake.coreapi.drafting

import com.clientintake.coreapi.llm.LlmResponseSchema
import com.fasterxml.jackson.annotation.JsonInclude
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import io.micronaut.core.type.Argument
import io.micronaut.json.JsonMapper
import io.micronaut.serde.annotation.Serdeable
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.inject.Singleton
import tools.jackson.core.JacksonException

/**
 * The model's drafting output (LLD §8.3), validated by [DraftAnalysisValidator]. Stored with the draft as its
 * `analysis`; [relief] and [materialFacts] feed the Form 14A shell ([Form14AInput]).
 *
 * Holds client data: never log it, and keep it out of `toString`. Serialized with every field, empty ones included
 * (`ALWAYS`), so the copy stored on the draft reads back.
 */
@Serdeable
@JsonInclude(JsonInclude.Include.ALWAYS)
data class DraftAnalysis(
    val caseSummary: String,
    val relief: List<String>,
    /** Pleading paragraphs in the fact scaffold's order, without numbers. Gaps are bracketed placeholders. */
    val materialFacts: List<String>,
    val causesOfAction: List<CauseOfActionAssessment>,
    val limitationAssessment: String,
    /** The facts to obtain from the client. */
    val gaps: List<String>,
) {
    override fun toString() =
        "DraftAnalysis(relief=${relief.size}, materialFacts=${materialFacts.size}, causesOfAction=${causesOfAction.size}, " +
            "gaps=${gaps.size})"
}

@Serdeable
@JsonInclude(JsonInclude.Include.ALWAYS)
data class CauseOfActionAssessment(
    val name: String,
    val elements: List<ElementAssessment>,
) {
    override fun toString() = "CauseOfActionAssessment(elements=${elements.size})"
}

@Serdeable
@JsonInclude(JsonInclude.Include.ALWAYS)
data class ElementAssessment(
    val element: String,
    /** `supported` or `gap` (the schema allows nothing else). */
    @field:Schema(type = "string", allowableValues = ["supported", "gap"])
    val status: String,
    val note: String,
) {
    override fun toString() = "ElementAssessment(status=$status)"
}

/** The outcome of checking one model response: the analysis, or the problems to send back to the model. */
sealed interface DraftAnalysisCheck {
    class Valid(
        val analysis: DraftAnalysis,
    ) : DraftAnalysisCheck

    /** [problems] describe the response and may quote it: send them to the model only, never log them. */
    class Invalid(
        val problems: List<String>,
    ) : DraftAnalysisCheck {
        override fun toString() = "Invalid(problems=${problems.size})"
    }
}

private const val SCHEMA_RESOURCE = "/drafting/draft-analysis.schema.json"

/** At most this many schema errors are sent back to the model; the first few are enough to correct it. */
private const val MAX_SCHEMA_PROBLEMS = 20

/**
 * Checks model output: JSON, then the schema (`drafting/draft-analysis.schema.json`), then the drafting rules (no
 * blank text, no case citations, no statute outside the template). Never trusts a provider's structured-output
 * guarantee. The schema uses only keywords that strict structured output accepts, so "not blank" is checked here.
 */
@Singleton
class DraftAnalysisValidator(
    private val jsonMapper: JsonMapper,
) {
    private val schemaText = javaClass.getResource(SCHEMA_RESOURCE)!!.readText()
    private val schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12).getSchema(schemaText)
    private val treeMapper =
        tools.jackson.databind.json
            .JsonMapper()

    /** The schema, for `response_format`. */
    val responseSchema =
        LlmResponseSchema(
            name = "draft_analysis",
            schema = jsonMapper.readValue(schemaText, Argument.mapOf(String::class.java, Any::class.java))!!,
        )

    fun check(
        output: String,
        template: MatterTemplate,
    ): DraftAnalysisCheck {
        val json = stripCodeFence(output)
        val tree =
            try {
                treeMapper.readTree(json)
            } catch (_: JacksonException) {
                return DraftAnalysisCheck.Invalid(listOf("The response is not valid JSON. Respond with only the JSON object."))
            }
        val schemaErrors = schema.validate(tree)
        if (schemaErrors.isNotEmpty()) {
            return DraftAnalysisCheck.Invalid(schemaErrors.take(MAX_SCHEMA_PROBLEMS).map { "Schema: ${it.message}" })
        }
        val analysis = jsonMapper.readValue(json, DraftAnalysis::class.java)!!
        val problems = draftingRuleProblems(analysis, template)
        return if (problems.isEmpty()) DraftAnalysisCheck.Valid(analysis) else DraftAnalysisCheck.Invalid(problems)
    }
}

/** Some models wrap JSON in a Markdown code fence despite instructions; the prototype stripped it too. */
internal fun stripCodeFence(output: String): String {
    val trimmed = output.trim()
    val fence = Regex("""^```[a-zA-Z]*\s*\n(.*)\n\s*```$""", RegexOption.DOT_MATCHES_ALL).find(trimmed)
    return fence?.groupValues?.get(1)?.trim() ?: trimmed
}

/** Every text in the analysis, with its JSON path for error messages. */
private fun DraftAnalysis.texts(): List<Pair<String, String>> =
    buildList {
        add("caseSummary" to caseSummary)
        relief.forEachIndexed { i, it -> add("relief[$i]" to it) }
        materialFacts.forEachIndexed { i, it -> add("materialFacts[$i]" to it) }
        causesOfAction.forEachIndexed { i, cause ->
            add("causesOfAction[$i].name" to cause.name)
            cause.elements.forEachIndexed { j, it ->
                add("causesOfAction[$i].elements[$j].element" to it.element)
                add("causesOfAction[$i].elements[$j].note" to it.note)
            }
        }
        add("limitationAssessment" to limitationAssessment)
        gaps.forEachIndexed { i, it -> add("gaps[$i]" to it) }
    }

/** Element notes may be empty (nothing to add); every other text must say something. */
private fun isOptional(path: String) = path.endsWith(".note")

internal fun draftingRuleProblems(
    analysis: DraftAnalysis,
    template: MatterTemplate,
): List<String> {
    val allowedStatutes = template.statutes.joinToString("; ")
    return analysis.texts().flatMap { (path, text) ->
        buildList {
            if (text.isBlank() && !isOptional(path)) add("$path is blank.")
            if (citesCase(text)) add("$path appears to cite a case. Case citations are not allowed.")
            if (namesStatuteOutside(text, template)) {
                add("$path names a statute or regulation not in the template. Use only: $allowedStatutes.")
            }
        }
    }
}

// Case citations: a style of cause ("Smith v. Jones", "R v Jordan"), a neutral citation ("2019 ONCA 123",
// "2008 CanLII 1234"), or a law report ("[1932] AC 562", "(1990), 74 O.R. (2d) 225", "S.C.R.").
private val CASE_CITATION_PATTERNS =
    listOf(
        Regex("""\b[A-Z][\p{L}'’.&-]*(?:\s+[A-Z][\p{L}'’.&-]*)*\s+vs?\.?\s+[A-Z]"""),
        Regex("""\b(?:19|20)\d{2}\s+[A-Z][A-Za-z]*[A-Z]\s+\d+\b"""),
        Regex("""\[(?:1[89]|20)\d{2}]\s+(?:\d+\s+)?[A-Z]"""),
        Regex("""\((?:1[89]|20)\d{2}\),\s*\d+\s+[A-Z]"""),
        Regex("""\b(?:S\.C\.R\.|D\.L\.R\.|O\.R\.\s*\(\d|CanLII\b)"""),
    )

internal fun citesCase(text: String) = CASE_CITATION_PATTERNS.any { it.containsMatchIn(text) }

// A named Act ("Highway Traffic Act", "Courts of Justice Act", "Limitations Act, 2002"), a statute citation
// ("R.S.O. 1990, c. N.1", "S.O. 2002, c. 24"), or a regulation ("O. Reg. 461/96", "R.R.O. 1990, Reg. 194").
internal val ACT_NAME = Regex("""\b[A-Z][\p{L}'’-]*(?:\s+(?:of|and|the|for|on|to|in|[A-Z][\p{L}'’-]*))*\s+Act\b""")
private val STATUTE_CITATION = Regex("""\b(?:R\.S\.O\.|S\.O\.|R\.S\.C\.|S\.C\.)\s*(?:1[89]|20)\d{2},\s*c\.\s*[A-Z]?[\d.]*\d""")
private val REGULATION = Regex("""\b(?:O\.\s*Reg\.|R\.R\.O\.\s*(?:1[89]|20)\d{2},?\s*Reg\.)\s*\d+""")

private fun normalizeStatute(text: String) = text.replace('’', '\'').replace(Regex("""\s+"""), " ").lowercase()

/**
 * True if [text] names an Act or cites a statute the template doesn't plead, or cites any regulation. An Act is
 * allowed when the mention ends with one the template names ("the Negligence Act" matches "Negligence Act"). The
 * template's relief names Acts too (the Courts of Justice Act, for interest), so those count as the template's.
 */
internal fun namesStatuteOutside(
    text: String,
    template: MatterTemplate,
): Boolean {
    if (REGULATION.containsMatchIn(text)) return true
    val templateText = (template.statutes + template.standardRelief).joinToString("\n")
    val allowedActs = ACT_NAME.findAll(templateText).map { normalizeStatute(it.value) }.toSet()
    val allowedCitations = STATUTE_CITATION.findAll(templateText).map { normalizeStatute(it.value) }.toSet()
    val unknownAct =
        ACT_NAME.findAll(text).map { normalizeStatute(it.value) }.any { act ->
            allowedActs.none { act == it || act.endsWith(" $it") }
        }
    val unknownCitation = STATUTE_CITATION.findAll(text).any { normalizeStatute(it.value) !in allowedCitations }
    return unknownAct || unknownCitation
}
