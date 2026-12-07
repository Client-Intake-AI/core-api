package com.clientintake.coreapi.conflicts

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class NormalizeNameTest {
    @ParameterizedTest(name = "\"{0}\" -> \"{1}\"")
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        ignoreLeadingAndTrailingWhitespace = false,
        value = [
            // Case
            "ABC HOLDINGS|abc holdings",
            "Robert B. Smith|robert b smith",
            // Punctuation becomes a word break
            "O'Brien-Walsh|o brien walsh",
            "A.B.C. Holdings|a b c holdings",
            "Smith & Jones, LLP|smith jones",
            // Legal suffixes, with or without a period, wherever they appear
            "Northgate Property Management Inc.|northgate property management",
            "ABC Holdings Ltd.|abc holdings",
            "ABC Holdings Limited|abc holdings",
            "Acme Corp.|acme",
            "Acme Corporation|acme",
            "Acme Incorporated|acme",
            "Crestline Insurance Company|crestline insurance",
            "Crestline Insurance Co.|crestline insurance",
            "Baker LLC|baker",
            "Baker LP|baker",
            "Baker ULC|baker",
            "Baker PLC|baker",
            "Société Tremblay Ltée|societe tremblay",
            "Co-operators General|operators general",
            // A suffix inside a longer word is kept
            "Incline Coffee|incline coffee",
            "Costco Wholesale|costco wholesale",
            // Extra whitespace
            "  Robert   B.\tSmith  |robert b smith",
            // Accents and letters that don't decompose
            "Hélène Côté|helene cote",
            "José Muñoz|jose munoz",
            "Søren Ærø|soren aero",
            "Cœur Groß|coeur gross",
            // Non-Latin letters are kept, so those names can still match
            "Иван Петров|иван петров",
            // Numbered companies keep their number
            "1234567 Ontario Inc.|1234567 ontario",
            // Nothing left to compare
            "Inc.|\"\"",
            "Ltd. Co.|\"\"",
            "\"   \"|\"\"",
            "\"\"|\"\"",
            "...|\"\"",
        ],
    )
    fun `normalize lower-cases, folds accents, strips punctuation and legal suffixes, and collapses whitespace`(
        input: String,
        expected: String,
    ) {
        assertEquals(expected, normalizeName(input))
    }
}
