package com.clientintake.coreapi.conflicts

import com.clientintake.coreapi.db.jooq.enums.ConflictMatchedOn
import com.clientintake.coreapi.db.jooq.enums.ConflictRisk
import jakarta.inject.Singleton
import java.text.Normalizer
import java.util.Locale
import java.util.UUID

/**
 * A conflict list entry as the matcher sees it. Callers pass active entries only: soft-deleted entries
 * (`deleted_at IS NOT NULL`) are never matched.
 */
data class ConflictCandidate(
    val id: UUID,
    val name: String,
    val aliases: List<String> = emptyList(),
)

/** One entered name that resembles one conflict list entry. A match is a flag for a lawyer, never a decision. */
data class ConflictMatchResult(
    val enteredName: String,
    val recordId: UUID,
    val risk: ConflictRisk,
    val matchedOn: ConflictMatchedOn,
) {
    // The entered name is client data: keep it out of anything that might be logged.
    override fun toString() = "ConflictMatchResult(recordId=$recordId, risk=$risk, matchedOn=$matchedOn)"
}

/**
 * Compares entered names (the client, opposing parties, others involved) with the firm's conflict list
 * (LLD §8.2). Pure: no database or HTTP access. Behind an interface so a fuzzier matcher can replace it.
 */
interface ConflictMatcher {
    /**
     * Returns at most one match per (entered name, record) pair, in entered-name then record order. Blank names,
     * and names that normalize to nothing, are ignored. Entered names that normalize the same are checked once,
     * under the first spelling given.
     */
    fun match(
        enteredNames: List<String>,
        records: List<ConflictCandidate>,
    ): List<ConflictMatchResult>
}

/**
 * The prototype's rule (`matchAgainstRegister`), extended to aliases:
 * - identical normalized names are [ConflictRisk.EXACT];
 * - one normalized name containing the other, or sharing a token of [MIN_SHARED_TOKEN_LENGTH]+ characters, is
 *   [ConflictRisk.POSSIBLE].
 *
 * A record is compared on its name and each alias. The strongest result wins (exact over possible), and on a tie
 * the name wins over an alias.
 */
@Singleton
class TokenOverlapConflictMatcher : ConflictMatcher {
    override fun match(
        enteredNames: List<String>,
        records: List<ConflictCandidate>,
    ): List<ConflictMatchResult> {
        val prepared = records.map(::PreparedRecord)
        val checked = mutableSetOf<String>()
        return enteredNames.map(String::trim).flatMap { name ->
            val entered = ComparableName(name)
            if (entered.normalized.isEmpty() || !checked.add(entered.normalized)) return@flatMap emptyList()
            prepared.mapNotNull { record ->
                record.bestMatch(entered)?.let { (risk, matchedOn) ->
                    ConflictMatchResult(name, record.id, risk, matchedOn)
                }
            }
        }
    }

    private class PreparedRecord(
        candidate: ConflictCandidate,
    ) {
        val id = candidate.id
        private val names =
            listOf(ComparableName(candidate.name) to ConflictMatchedOn.NAME) +
                candidate.aliases.map { ComparableName(it) to ConflictMatchedOn.ALIAS }

        fun bestMatch(entered: ComparableName): Pair<ConflictRisk, ConflictMatchedOn>? =
            names
                .mapNotNull { (name, matchedOn) -> risk(entered, name)?.let { it to matchedOn } }
                .minWithOrNull(compareBy({ it.first != ConflictRisk.EXACT }, { it.second != ConflictMatchedOn.NAME }))
    }

    private class ComparableName(
        raw: String,
    ) {
        val normalized = normalizeName(raw)
        val significantTokens = normalized.split(' ').filter { it.length >= MIN_SHARED_TOKEN_LENGTH }.toSet()
    }

    private companion object {
        const val MIN_SHARED_TOKEN_LENGTH = 4

        fun risk(
            entered: ComparableName,
            record: ComparableName,
        ): ConflictRisk? {
            val a = entered.normalized
            val b = record.normalized
            return when {
                // An entry or alias that is only a legal suffix ("Inc.") would otherwise be contained in every name.
                b.isEmpty() -> null
                a == b -> ConflictRisk.EXACT
                a.contains(b) || b.contains(a) -> ConflictRisk.POSSIBLE
                entered.significantTokens.any { it in record.significantTokens } -> ConflictRisk.POSSIBLE
                else -> null
            }
        }
    }
}

/** Words dropped wherever they appear, as in the prototype, so "ABC Holdings Ltd." and "ABC Holdings" are equal. */
private val LEGAL_SUFFIXES =
    setOf(
        "inc",
        "incorporated",
        "ltd",
        "limited",
        "ltee",
        "corp",
        "corporation",
        "co",
        "company",
        "llp",
        "llc",
        "lp",
        "ulc",
        "plc",
    )

/** Letters that don't decompose into a base letter plus accent. */
private val UNDECOMPOSABLE_LETTERS = mapOf('ø' to "o", 'æ' to "ae", 'œ' to "oe", 'ß' to "ss", 'ł' to "l", 'đ' to "d")

private val COMBINING_MARKS = Regex("\\p{M}+")
private val NOT_LETTER_OR_DIGIT = Regex("[^\\p{L}\\p{N}]+")

/**
 * The form names are compared in: lower case, accents folded (é → e), punctuation as spaces, legal suffixes
 * removed, whitespace collapsed. Returns "" for a name with nothing left to compare (blank, or only a suffix).
 * Also written to `conflict_record.normalized_name`.
 */
fun normalizeName(name: String): String {
    val lower = name.lowercase(Locale.ROOT)
    val folded =
        Normalizer
            .normalize(lower, Normalizer.Form.NFKD)
            .replace(COMBINING_MARKS, "")
            .map { UNDECOMPOSABLE_LETTERS[it] ?: it.toString() }
            .joinToString("")
    return folded
        .split(NOT_LETTER_OR_DIGIT)
        .filter { it.isNotEmpty() && it !in LEGAL_SUFFIXES }
        .joinToString(" ")
}
