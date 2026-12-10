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
 * The gaps with no placeholder of their own in [pleadingTexts] (relief items and material-fact paragraphs), each as an
 * added placeholder ([gapPlaceholder]).
 *
 * A gap counts as placed when a placeholder names it: every word that identifies the gap (4+ characters, boilerplate
 * such as "confirmed" ignored) is either in one placeholder, as `[DATE OF THE COLLISION TO BE CONFIRMED]` places
 * "Date of the collision", or in an item holding a single placeholder that shares at least one of those words, as
 * `General damages for personal injury [AMOUNT TO BE CONFIRMED]` places "Amount of general damages for personal
 * injury". `On [DATE TO BE CONFIRMED], the vehicles collided.` doesn't place "Date of the surgery": nothing says which
 * date. In an item with two or more placeholders, only each placeholder's own words count, so one can't be read as
 * covering a fact the item names next to another. The rule errs towards adding a placeholder: a redundant one costs
 * the lawyer a deletion, a missing one could hide a fact still to obtain.
 */
internal fun unplacedGapPlaceholders(
    gaps: List<String>,
    pleadingTexts: List<String>,
): List<String> {
    val places = pleadingTexts.flatMap(::placeholderPlaces)
    return gaps
        .filter { it.isNotBlank() }
        .filter { gap ->
            val words = factWords(gap)
            words.isEmpty() || places.none { it.names(words) }
        }.map(::gapPlaceholder)
}

/** A placeholder's own words, and the words of the item around it that may name the fact with it. */
private class PlaceholderPlace(
    val placeholderWords: Set<String>,
    val itemWords: Set<String>,
) {
    fun names(gapWords: Set<String>) =
        placeholderWords.containsAll(gapWords) || (placeholderWords.any { it in gapWords } && itemWords.containsAll(gapWords))
}

/** The placeholders in one relief item or material-fact paragraph. Item words count only when it has one placeholder. */
private fun placeholderPlaces(text: String): List<PlaceholderPlace> {
    val placeholders = PLACEHOLDER.findAll(text).map { factWords(it.value) }.toList()
    return if (placeholders.size == 1) {
        listOf(PlaceholderPlace(placeholders.single(), factWords(text)))
    } else {
        placeholders.map { PlaceholderPlace(it, it) }
    }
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
