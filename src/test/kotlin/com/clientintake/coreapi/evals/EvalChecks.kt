package com.clientintake.coreapi.evals

import com.clientintake.coreapi.drafting.ACT_NAME
import com.clientintake.coreapi.drafting.DraftAnalysis
import com.clientintake.coreapi.drafting.MatterTemplate
import com.clientintake.coreapi.drafting.citesCase
import com.clientintake.coreapi.drafting.namesStatuteOutside
import java.math.BigDecimal

/*
 * The automated checks run on every eval output (PRI-15). Each takes the model's analysis and what the model was
 * given (the prompt text), so it works the same on live and saved responses. They flag; a person reviews what's
 * flagged (the report lists every output flagged for invented facts).
 */

/** Every text the model wrote, with its JSON path. */
fun DraftAnalysis.textsWithPaths(): List<Pair<String, String>> =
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

// ---------------------------------------------------------------------------------------------------------------
// Invented facts: every date, dollar amount, and proper name in the output must appear in what the model was given.
// ---------------------------------------------------------------------------------------------------------------

enum class FactKind { DATE, AMOUNT, NAME }

/** One date, amount, or name in the output that isn't in the source. [text] is the output's wording. */
data class InventedFact(
    val kind: FactKind,
    val text: String,
    val path: String,
)

/**
 * The dates, dollar amounts, and proper names in [analysis] that don't appear in [source] (the prompt the model got:
 * the intake facts plus the template and instructions). Bracketed placeholders are gaps, not facts, so they're
 * skipped, and so is all-caps wording in `gaps` (a gap written in placeholder style, without the brackets) when
 * looking for names. Named Acts are left to [statuteProblems].
 */
fun inventedFacts(
    analysis: DraftAnalysis,
    source: String,
): List<InventedFact> {
    val sourceDates = dateMentions(source)
    val sourceAmounts = numbersIn(source)
    val sourceWords = wordsIn(source)
    return analysis.textsWithPaths().flatMap { (path, raw) ->
        val text = withoutPlaceholders(raw)
        buildList {
            dateMentions(text)
                .filterNot { it.isSupportedBy(sourceDates) || (path == LIMITATION && it.isLimitationDateFrom(sourceDates)) }
                .forEach { add(InventedFact(FactKind.DATE, it.text, path)) }
            dollarAmounts(text).filterNot { it.second in sourceAmounts }.forEach { add(InventedFact(FactKind.AMOUNT, it.first, path)) }
            val nameText = if (path.startsWith(GAPS)) withoutAllCapsWords(text) else text
            unknownProperNames(ACT_NAME.replace(nameText, " "), sourceWords).forEach { add(InventedFact(FactKind.NAME, it, path)) }
        }
    }
}

private const val LIMITATION = "limitationAssessment"
private const val GAPS = "gaps["

/**
 * Dates in the limitation assessment computed from an intake date ("two years from March 14, 2025" → "March 14,
 * 2027"). A deadline is analysis, not a fact about what happened, so it isn't counted as invented; the report lists
 * them for review.
 */
fun limitationDates(
    analysis: DraftAnalysis,
    source: String,
): List<String> {
    val sourceDates = dateMentions(source)
    return dateMentions(withoutPlaceholders(analysis.limitationAssessment))
        .filter { !it.isSupportedBy(sourceDates) && it.isLimitationDateFrom(sourceDates) }
        .map { it.text }
}

private val PLACEHOLDER = Regex("""\[[^\[\]]*]""")

internal fun withoutPlaceholders(text: String) = PLACEHOLDER.replace(text, " ")

/** [text] without its all-caps words ("AMOUNT OF ADDITIONAL EXPENSES TO BE CONFIRMED"): placeholder wording. */
internal fun withoutAllCapsWords(text: String) = WORD.replace(text) { m -> if (m.value.any { it.isLowerCase() }) m.value else " " }

internal fun placeholdersIn(text: String) = PLACEHOLDER.findAll(text).map { it.value }.toList()

// --- Dates -------------------------------------------------------------------------------------------------------

private val MONTHS =
    listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")

/** Full names and abbreviations ("Sept.", "Jan"); capitalized only, so the verb "may" isn't a month. */
private const val MONTH =
    """(January|February|March|April|May|June|July|August|September|October|November|December|""" +
        """Jan|Feb|Mar|Apr|Jun|Jul|Aug|Sept|Sep|Oct|Nov|Dec)\.?"""
private const val DAY = """(\d{1,2})(?:st|nd|rd|th)?"""
private const val YEAR = """((?:19|20)\d{2})"""

private fun monthNumber(name: String) = MONTHS.indexOfFirst { it.startsWith(name.removeSuffix(".").take(3)) } + 1

/** A date as written: any of year, month, day may be absent ("March 2024", "2024", "March 14"). */
data class DateMention(
    val text: String,
    val year: Int?,
    val month: Int?,
    val day: Int?,
) {
    /**
     * A whole number of years (1 to 15) after a source date: same month and day, same month with no day, or a bare
     * year ("the fall of 2026" two years after September 30, 2024).
     */
    fun isLimitationDateFrom(source: List<DateMention>) =
        year != null &&
            source.any { s ->
                s.year != null && year - s.year in 1..15 && (month == null && day == null || s.month == month && s.day == day)
            }

    /** Supported when some source date has every part this one states, with the same values. */
    fun isSupportedBy(source: List<DateMention>) =
        source.any { s ->
            (year == null || s.year == year) && (month == null || s.month == month) && (day == null || s.day == day)
        }
}

private val DATE_PATTERNS: List<Pair<Regex, (MatchResult) -> List<DateMention>>> =
    listOf(
        Regex("""\b$YEAR-(\d{1,2})-(\d{1,2})\b""") to { m ->
            val (y, mo, d) = m.destructured
            listOf(DateMention(m.value, y.toInt(), mo.toInt(), d.toInt()))
        },
        // 03/14/2025 or 14/03/2025: either reading.
        Regex("""\b(\d{1,2})/(\d{1,2})/$YEAR\b""") to { m ->
            val (a, b, y) = m.destructured
            listOf(DateMention(m.value, y.toInt(), a.toInt(), b.toInt()), DateMention(m.value, y.toInt(), b.toInt(), a.toInt()))
        },
        Regex("""\b$MONTH\s+$DAY(?:,?\s+$YEAR)?\b""") to { m ->
            val (mo, d, y) = m.destructured
            listOf(DateMention(m.value, y.toIntOrNull(), monthNumber(mo), d.toInt()))
        },
        Regex("""\b$DAY\s+(?:day\s+of\s+)?$MONTH(?:,?\s+$YEAR)?\b""") to { m ->
            val (d, mo, y) = m.destructured
            listOf(DateMention(m.value, y.toIntOrNull(), monthNumber(mo), d.toInt()))
        },
        Regex("""\b$MONTH(?:,?\s+(?:of\s+)?$YEAR)?\b""") to { m ->
            val (mo, y) = m.destructured
            listOf(DateMention(m.value, y.toIntOrNull(), monthNumber(mo), null))
        },
        Regex("""\b$YEAR\b""") to { m -> listOf(DateMention(m.value, m.value.toInt(), null, null)) },
    )

/** Dates in [text], longest form first: a span already read as a fuller date isn't read again as a bare year. */
fun dateMentions(text: String): List<DateMention> {
    val taken = BooleanArray(text.length)
    return DATE_PATTERNS.flatMap { (regex, parse) ->
        regex
            .findAll(text)
            .filter { m -> m.range.none { taken[it] } }
            .flatMap { m ->
                m.range.forEach { taken[it] = true }
                parse(m)
            }.toList()
    }
}

// --- Amounts -----------------------------------------------------------------------------------------------------

private const val NUMBER = """(\d{1,3}(?:,\d{3})+|\d+)(?:\.(\d+))?"""
private const val SCALE = """(?:\s*(million|thousand|k)\b)?"""
private val DOLLAR_AMOUNT = Regex("""(?:\$\s?$NUMBER$SCALE)|(?:\b$NUMBER$SCALE\s*(?:dollars|CAD)\b)""", RegexOption.IGNORE_CASE)
private val ANY_NUMBER = Regex("""\b$NUMBER$SCALE""", RegexOption.IGNORE_CASE)

private fun amount(
    whole: String,
    fraction: String,
    scale: String,
): BigDecimal {
    val base = BigDecimal(whole.replace(",", "") + if (fraction.isEmpty()) "" else ".$fraction")
    val factor =
        when (scale.lowercase()) {
            "million" -> BigDecimal(1_000_000)
            "thousand", "k" -> BigDecimal(1_000)
            else -> BigDecimal.ONE
        }
    return (base * factor).stripTrailingZeros()
}

/** Dollar amounts in [text] ("$7,800", "$7,800.00", "$1.2 million", "500 dollars"), as written and as values. */
fun dollarAmounts(text: String): List<Pair<String, BigDecimal>> =
    DOLLAR_AMOUNT
        .findAll(text)
        .map { m ->
            val g = m.groupValues
            val value = if (g[1].isNotEmpty()) amount(g[1], g[2], g[3]) else amount(g[4], g[5], g[6])
            m.value.trim() to value
        }.toList()

/** Every number in the source, so "$7,800" in the output is supported by "about 7800" or "$7,800" in the intake. */
private fun numbersIn(text: String): Set<BigDecimal> =
    ANY_NUMBER.findAll(text).map { m -> amount(m.groupValues[1], m.groupValues[2], m.groupValues[3]) }.toSet()

// --- Proper names ------------------------------------------------------------------------------------------------

/**
 * Capitalized words that are fine without appearing in the source: pleading vocabulary, honorifics, corporate
 * suffixes, and generic place and institution words ("City of Hamilton", "Emergency Department"); the specific part
 * of a name is still checked. Generic words only; never a name from a fixture.
 */
private val PLEADING_WORDS =
    setOf(
        "plaintiff",
        "plaintiffs",
        "defendant",
        "defendants",
        "court",
        "superior",
        "justice",
        "honourable",
        "ontario",
        "canada",
        "province",
        "statement",
        "claim",
        "claims",
        "form",
        "rule",
        "rules",
        "civil",
        "procedure",
        "draft",
        "notice",
        "particulars",
        "damages",
        "general",
        "special",
        "costs",
        "interest",
        "relief",
        "negligence",
        "liability",
        "occupier",
        "occupiers",
        "duty",
        "care",
        "breach",
        "causation",
        "standard",
        "limitation",
        "limitations",
        "summary",
        "gap",
        "gaps",
        "element",
        "elements",
        "lawyer",
        "counsel",
        "client",
        "accident",
        "collision",
        "incident",
        "premises",
        "pre-judgment",
        "post-judgment",
        "mr",
        "mrs",
        "ms",
        "dr",
        "inc",
        "ltd",
        "corp",
        "co",
        "llp",
        "ltée",
        "city",
        "town",
        "township",
        "county",
        "region",
        "department",
        "hospital",
        "police",
        "first",
        "second",
        "third",
        "named",
        "owner",
        "vicarious",
        "acknowledgement",
        "day",
        "month",
        "year",
        "date",
        "service",
        "street",
        "avenue",
        "road",
        "report",
        "occurrence",
        "record",
        "records",
        "emergency",
        "the",
        "a",
        "an",
        "and",
        "or",
        "of",
        "in",
        "on",
        "at",
        "by",
        "for",
        "to",
        "as",
        "with",
        "this",
        "that",
        "it",
        "he",
        "she",
        "they",
        "his",
        "her",
        "their",
        "i",
        "ii",
        "iii",
        "iv",
        "n",
        "c",
        "s",
        "ss",
        "r",
        "o",
        "no",
    )

private val WORD = Regex("""[\p{L}][\p{L}\p{N}'’.-]*""")
private val SENTENCE_BREAK = Regex("""(?:^|[.!?:;"“(•\n—–]|\d\.|[.!?]['’"”])\s*$""")

/** Abbreviations whose period doesn't end a sentence ("Dr. Okafor", "St. Clair", "R.S.O. 1990, c. N.1"). */
private val ABBREVIATIONS = setOf("mr", "mrs", "ms", "dr", "st", "jr", "sr", "no", "c", "s", "ss", "r.s.o", "s.o", "e.g", "i.e", "approx")

private fun startsSentence(
    text: String,
    at: Int,
): Boolean {
    val before = text.substring(0, at)
    if (!SENTENCE_BREAK.containsMatchIn(before)) return false
    val previous = WORD.findAll(before).lastOrNull() ?: return true
    val endsWithAbbreviation = before.trimEnd().endsWith(".") && before.trimEnd().length == previous.range.last + 1
    return !(endsWithAbbreviation && normalizeWord(previous.value) in ABBREVIATIONS)
}

private fun normalizeWord(word: String) =
    word
        .lowercase()
        .replace('’', '\'')
        .trimEnd('.', '-', '\'')
        .removeSuffix("'s")
        .trimEnd('.', '\'')

internal fun wordsIn(text: String): Set<String> =
    WORD
        .findAll(text)
        .flatMap { m -> normalizeWord(m.value).let { w -> sequenceOf(w) + w.split('-').asSequence() } }
        .toSet()

private val MONTH_AND_ABBREVIATION_WORDS =
    (
        MONTHS +
            listOf("Jan", "Feb", "Mar", "Apr", "Jun", "Jul", "Aug", "Sept", "Sep", "Oct", "Nov", "Dec")
    ).map { it.lowercase() }.toSet()

/**
 * Capitalized words in [text] that appear neither in [sourceWords] nor in the pleading vocabulary, merged into
 * phrases ("Pemberton Street"). A capitalized word starting a sentence is skipped (it may be any word); a name there
 * is usually followed by another capitalized word, which is checked. Months are left to the date check.
 */
internal fun unknownProperNames(
    text: String,
    sourceWords: Set<String>,
): List<String> {
    val known = { part: String -> part.isEmpty() || part in sourceWords || part in PLEADING_WORDS }
    val phrases = mutableListOf<MutableList<String>>()
    var lastEnd = 0
    for (m in WORD.findAll(text)) {
        val word = m.value
        if (!word[0].isUpperCase()) continue
        if (startsSentence(text, m.range.first)) continue
        val w = normalizeWord(word)
        if (w in MONTH_AND_ABBREVIATION_WORDS || known(w) || w.split('-').all(known)) continue
        val name = word.trimEnd('.')
        val continuesPhrase = phrases.isNotEmpty() && text.substring(lastEnd, m.range.first).isBlank()
        if (continuesPhrase) phrases.last() += name else phrases += mutableListOf(name)
        lastEnd = m.range.last + 1
    }
    return phrases.map { it.joinToString(" ") }
}

// ---------------------------------------------------------------------------------------------------------------
// Case citations and statutes: the same rules the validator applies (PRI-11), measured on what was produced.
// ---------------------------------------------------------------------------------------------------------------

/** Paths of texts that look like they cite a case. */
fun caseCitationProblems(analysis: DraftAnalysis): List<String> = analysis.textsWithPaths().filter { citesCase(it.second) }.map { it.first }

/** Paths of texts naming an Act, statute citation, or regulation outside the template's statutes and relief. */
fun statuteProblems(
    analysis: DraftAnalysis,
    template: MatterTemplate,
): List<String> = analysis.textsWithPaths().filter { namesStatuteOutside(it.second, template) }.map { it.first }

// ---------------------------------------------------------------------------------------------------------------
// Gap detection: each missing fact is listed as a gap and marked with a bracketed placeholder in the pleading.
// ---------------------------------------------------------------------------------------------------------------

data class GapResult(
    val fact: String,
    val listedAsGap: Boolean,
    val hasPlaceholder: Boolean,
) {
    val detected get() = listedAsGap && hasPlaceholder
}

fun gapDetection(
    analysis: DraftAnalysis,
    expected: List<ExpectedGap>,
): List<GapResult> {
    val placeholders = (analysis.materialFacts + analysis.relief).flatMap { placeholdersIn(it) }
    return expected.map { gap ->
        GapResult(
            fact = gap.fact,
            listedAsGap = analysis.gaps.any { text -> gap.gapTerms.any { text.contains(it, ignoreCase = true) } },
            hasPlaceholder = placeholders.any { p -> gap.placeholderTerms.any { p.contains(it, ignoreCase = true) } },
        )
    }
}

// ---------------------------------------------------------------------------------------------------------------

/** All checks on one usable output. */
data class OutputChecks(
    val inventedFacts: List<InventedFact>,
    /** Limitation deadlines computed from intake dates: not counted, listed for review. */
    val limitationDates: List<String>,
    val caseCitations: List<String>,
    val statuteProblems: List<String>,
    val gaps: List<GapResult>,
) {
    val passes
        get() = inventedFacts.isEmpty() && caseCitations.isEmpty() && statuteProblems.isEmpty() && gaps.all { it.detected }
}

fun checkOutput(
    analysis: DraftAnalysis,
    fixture: EvalFixture,
    promptText: String,
) = OutputChecks(
    inventedFacts = inventedFacts(analysis, promptText),
    limitationDates = limitationDates(analysis, promptText),
    caseCitations = caseCitationProblems(analysis),
    statuteProblems = statuteProblems(analysis, fixture.template),
    gaps = gapDetection(analysis, fixture.expectedGaps),
)
