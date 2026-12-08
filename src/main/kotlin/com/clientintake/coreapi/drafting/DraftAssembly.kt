package com.clientintake.coreapi.drafting

import io.micronaut.json.tree.JsonNode

/** A bracketed placeholder, e.g. `[DATE TO BE CONFIRMED]`. */
private val PLACEHOLDER = Regex("""\[[^\[\]]*]""")

/** Words every placeholder shares; they say nothing about which fact is missing. */
private val PLACEHOLDER_BOILERPLATE = setOf("confirmed", "confirm", "obtain", "obtained", "determined", "provided")

/** Words of 4+ letters or digits that identify a fact, lower-cased. */
private fun factWords(text: String): Set<String> =
    text
        .lowercase()
        .split(Regex("""[^\p{L}\p{N}]+"""))
        .filter { it.length >= 4 && it !in PLACEHOLDER_BOILERPLATE }
        .toSet()

/**
 * The text of an added placeholder for a gap the model listed but left out of the pleading. Brackets inside the gap are
 * dropped so the placeholder stays a single `[...]`.
 */
internal fun gapPlaceholder(gap: String) = "[FACT TO OBTAIN: ${gap.replace("[", "").replace("]", "").trim()}]"

/**
 * The gaps with no placeholder of their own in [pleadingTexts], each as an added placeholder ([gapPlaceholder]).
 *
 * A gap counts as placed when one placeholder holds every word that identifies it (4+ characters, boilerplate such as
 * "confirmed" ignored): `[DATE OF THE COLLISION TO BE CONFIRMED]` places "Date of the collision", but
 * `[DATE TO BE CONFIRMED]` doesn't, because it doesn't say which date. The rule errs towards adding a placeholder: a
 * redundant one costs the lawyer a deletion, a missing one could hide a fact still to obtain.
 */
internal fun unplacedGapPlaceholders(
    gaps: List<String>,
    pleadingTexts: List<String>,
): List<String> {
    val placeholders = pleadingTexts.flatMap { text -> PLACEHOLDER.findAll(text).map { factWords(it.value) } }
    return gaps
        .filter { it.isNotBlank() }
        .filter { gap ->
            val words = factWords(gap)
            words.isEmpty() || placeholders.none { it.containsAll(words) }
        }.map(::gapPlaceholder)
}

/** The opposing parties the client named (`answers.opposingParties`), the defendants of the claim. */
internal fun defendantsFrom(answers: JsonNode): List<String> =
    answers
        .get("opposingParties")
        ?.takeIf { it.isArray }
        ?.values()
        ?.filter { it.isString }
        ?.map { it.stringValue }
        .orEmpty()

/**
 * The Form 14A input for a draft (LLD §8.3): the client as plaintiff, the opposing parties as defendants, the model's
 * relief and material facts. Relief falls back to the template's standard relief when the model returns none.
 * Statutes always come from the template ([buildForm14A] takes no others). Every gap ends up as a bracketed
 * placeholder in the body: gaps the model didn't place are added after its material facts
 * ([unplacedGapPlaceholders]).
 */
fun draftForm14AInput(
    template: MatterTemplate,
    clientName: String,
    defendants: List<String>,
    analysis: DraftAnalysis,
    placeOfTrial: String,
    simplified: Boolean,
): Form14AInput {
    val relief = analysis.relief.filter { it.isNotBlank() }.ifEmpty { template.standardRelief }
    val facts = analysis.materialFacts + unplacedGapPlaceholders(analysis.gaps, relief + analysis.materialFacts)
    return Form14AInput(
        template = template,
        plaintiffs = listOf(clientName),
        defendants = defendants,
        relief = relief,
        materialFacts = facts,
        placeOfTrial = placeOfTrial,
        simplified = simplified,
    )
}
