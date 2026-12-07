package com.clientintake.coreapi.conflicts

import com.clientintake.coreapi.db.jooq.enums.ConflictMatchedOn.ALIAS
import com.clientintake.coreapi.db.jooq.enums.ConflictMatchedOn.NAME
import com.clientintake.coreapi.db.jooq.enums.ConflictRisk.EXACT
import com.clientintake.coreapi.db.jooq.enums.ConflictRisk.POSSIBLE
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import java.util.UUID

class ConflictMatcherTest {
    private val matcher: ConflictMatcher = TokenOverlapConflictMatcher()

    private fun record(
        name: String,
        vararg aliases: String,
    ) = ConflictCandidate(UUID.randomUUID(), name, aliases.toList())

    private fun matchOne(
        entered: String,
        record: ConflictCandidate,
    ) = matcher.match(listOf(entered), listOf(record))

    @Test
    fun `an identical normalized name is an exact match on name`() {
        val abc = record("ABC Holdings Ltd.")

        assertEquals(listOf(ConflictMatchResult("abc holdings, LIMITED", abc.id, EXACT, NAME)), matchOne("abc holdings, LIMITED", abc))
    }

    @Test
    fun `an entered name contained in the record name is a possible match`() {
        val smith = record("Robert B. Smith")

        assertEquals(listOf(ConflictMatchResult("Smith", smith.id, POSSIBLE, NAME)), matchOne("Smith", smith))
    }

    @Test
    fun `a record name contained in the entered name is a possible match`() {
        val smith = record("Robert B. Smith")

        assertEquals(POSSIBLE, matchOne("Dr. Robert B. Smith Jr.", smith).single().risk)
    }

    @Test
    fun `containment is on the normalized text, so part of a word counts, as in the prototype`() {
        assertEquals(POSSIBLE, matchOne("Crest", record("Crestline Insurance Company")).single().risk)
    }

    @Test
    fun `a shared token of four or more characters is a possible match`() {
        val smith = record("Robert B. Smith")

        assertEquals(listOf(ConflictMatchResult("Bob Smith", smith.id, POSSIBLE, NAME)), matchOne("Bob Smith", smith))
    }

    @Test
    fun `shared tokens shorter than four characters do not match`() {
        assertEquals(emptyList<ConflictMatchResult>(), matchOne("Ray Lee Tan", record("Ann Lee Ray")))
        assertEquals(emptyList<ConflictMatchResult>(), matchOne("ABC Roofing", record("ABC Holdings Ltd.")))
    }

    @Test
    fun `names that share only a legal suffix do not match`() {
        assertEquals(emptyList<ConflictMatchResult>(), matchOne("Baker Holdings Inc.", record("Northgate Property Inc.")))
        assertEquals(emptyList<ConflictMatchResult>(), matchOne("Acme Company", record("Crestline Insurance Company")))
        assertEquals(emptyList<ConflictMatchResult>(), matchOne("Zenith Corporation", record("Orbit Corporation")))
    }

    @Test
    fun `an entered name that is only a legal suffix is ignored`() {
        assertEquals(emptyList<ConflictMatchResult>(), matchOne("Inc.", record("Northgate Property Management Inc.")))
    }

    @Test
    fun `a record name or alias that is only a legal suffix matches nothing`() {
        assertEquals(emptyList<ConflictMatchResult>(), matchOne("Jane Doe", record("Inc.", "Ltd.")))
    }

    @Test
    fun `numbered companies with the same number are an exact match whatever the suffix`() {
        assertEquals(EXACT, matchOne("1234567 Ontario Limited", record("1234567 Ontario Inc.")).single().risk)
    }

    @Test
    fun `numbered companies with different numbers are a possible match through the shared place name`() {
        // Prototype behaviour: "ontario" is a shared token of 4+ characters. Left for a lawyer to dismiss.
        assertEquals(POSSIBLE, matchOne("7654321 Ontario Inc.", record("1234567 Ontario Inc.")).single().risk)
    }

    @Test
    fun `numbered companies with a number and no shared word do not match`() {
        assertEquals(emptyList<ConflictMatchResult>(), matchOne("7654321 Ontario Inc.", record("1234567 B.C. Ltd.")))
    }

    @Test
    fun `accents are folded before comparing`() {
        assertEquals(EXACT, matchOne("Helene Cote", record("Hélène Côté")).single().risk)
        assertEquals(EXACT, matchOne("SOCIÉTÉ TREMBLAY LTÉE", record("Societe Tremblay")).single().risk)
    }

    @Test
    fun `an alias match carries matched_on alias`() {
        val northgate = record("Northgate Property Management Inc.", "NPM Rentals", "Northgate Rentals")

        assertEquals(listOf(ConflictMatchResult("npm rentals", northgate.id, EXACT, ALIAS)), matchOne("npm rentals", northgate))
    }

    @Test
    fun `an exact alias match beats a possible name match`() {
        val record = record("Robert B. Smith", "Bob Smith")

        assertEquals(listOf(ConflictMatchResult("Bob Smith", record.id, EXACT, ALIAS)), matchOne("Bob Smith", record))
    }

    @Test
    fun `when the name and an alias match equally the name is reported`() {
        val record = record("Robert B. Smith", "Bobby Smith")

        assertEquals(listOf(ConflictMatchResult("Smith", record.id, POSSIBLE, NAME)), matchOne("Smith", record))
    }

    @Test
    fun `empty and whitespace-only names are ignored`() {
        val records = listOf(record("Robert B. Smith"), record("ABC Holdings Ltd."))

        assertEquals(emptyList<ConflictMatchResult>(), matcher.match(listOf("", " ", "\t\n", "  .  "), records))
    }

    @Test
    fun `the entered name is reported trimmed`() {
        assertEquals("Robert B. Smith", matchOne("  Robert B. Smith \n", record("Robert B. Smith")).single().enteredName)
    }

    @Test
    fun `one record matched by several entered names gives one match per pair`() {
        val smith = record("Robert B. Smith", "Bob Smith")
        val other = record("Crestline Insurance Company")

        val matches = matcher.match(listOf("Robert Smith", "Bob Smith", "Jane Doe"), listOf(smith, other))

        assertEquals(
            listOf(
                ConflictMatchResult("Robert Smith", smith.id, POSSIBLE, NAME),
                ConflictMatchResult("Bob Smith", smith.id, EXACT, ALIAS),
            ),
            matches,
        )
    }

    @Test
    fun `one entered name matching several records gives one match per record, in record order`() {
        val first = record("Crestline Insurance Company")
        val second = record("State Farm Insurance")

        val matches = matcher.match(listOf("Insurance Brokers Inc."), listOf(first, second))

        assertEquals(listOf(first.id, second.id), matches.map { it.recordId })
    }

    @Test
    fun `an entered name repeated or spelled the same after normalizing is checked once`() {
        val abc = record("ABC Holdings Ltd.")

        val matches = matcher.match(listOf("ABC Holdings Ltd.", "ABC Holdings Ltd.", "abc holdings", "A B C Holdings"), listOf(abc))

        assertEquals(
            listOf(
                ConflictMatchResult("ABC Holdings Ltd.", abc.id, EXACT, NAME),
                ConflictMatchResult("A B C Holdings", abc.id, POSSIBLE, NAME),
            ),
            matches,
        )
    }

    @Test
    fun `no records or no names gives no matches`() {
        assertEquals(emptyList<ConflictMatchResult>(), matcher.match(listOf("Robert B. Smith"), emptyList()))
        assertEquals(emptyList<ConflictMatchResult>(), matcher.match(emptyList(), listOf(record("Robert B. Smith"))))
    }

    @Test
    fun `a match's string form leaves out the entered name`() {
        val match = ConflictMatchResult("Robert B. Smith", UUID.randomUUID(), EXACT, NAME)

        assertFalse(match.toString().contains("Smith"))
    }
}
