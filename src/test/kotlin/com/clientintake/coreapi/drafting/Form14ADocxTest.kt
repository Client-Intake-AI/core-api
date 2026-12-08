package com.clientintake.coreapi.drafting

import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.ByteArrayInputStream
import java.io.File

/** The DOCX renderer (PRI-31), read back from the document XML. Synthetic parties and facts only. */
class Form14ADocxTest {
    private val input =
        Form14AInput(
            template = NEGLIGENCE_TEMPLATE,
            plaintiffs = listOf("Alex Example"),
            defendants = listOf("Sam Sample"),
            relief = listOf("General damages in the amount of [AMOUNT TO BE CONFIRMED]", "Costs of this action"),
            materialFacts =
                listOf(
                    "The plaintiff, Alex Example, is an individual residing in [CITY TO BE CONFIRMED], Ontario.",
                    "On or about [DATE TO BE CONFIRMED], the defendant's vehicle struck the plaintiff's vehicle.",
                ),
            placeOfTrial = "Toronto",
            simplified = true,
        )

    private val doc = buildForm14A(input)
    private val docx = renderForm14ADocx(doc)
    private val paragraphs = DocxXml.paragraphs(docx)

    private fun paragraph(text: String) = paragraphs.single { it.text == text }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.clientintake.coreapi.drafting.Form14ATest#goldenCases")
    fun `the DOCX text matches the text body line for line, as pinned by the Form 14A golden files`(
        name: String,
        input: Form14AInput,
    ) {
        val golden = File("src/test/resources/drafting/form14a/$name.txt").readText(Charsets.UTF_8)

        assertEquals(DocxXml.normalizedLines(golden), DocxXml.lines(DocxXml.paragraphs(renderForm14ADocx(buildForm14A(input)))))
    }

    @Test
    fun `claim paragraphs are numbered and relief is lettered as in the text body`() {
        val numbered = paragraphs.filter { it.text.matches(Regex("""\d+\.\t.*""")) }
        val lettered = paragraphs.filter { it.text.matches(Regex("""\([a-z]\)\t.*""")) }

        assertEquals(doc.claim.paragraphs.map { "${it.number}.\t${it.text}" }, numbered.map { it.text })
        assertEquals(
            listOf("(a)\tGeneral damages in the amount of [AMOUNT TO BE CONFIRMED];", "(b)\tCosts of this action;"),
            lettered.map { it.text },
        )
        numbered.forEach { assertEquals(720 to 720, it.left to it.hanging) }
        lettered.forEach { assertEquals(1440 to 720, it.left to it.hanging) }
    }

    @Test
    fun `every run is Times New Roman 12 pt`() {
        val runs = paragraphs.flatMap { it.runFonts }

        assertTrue(runs.isNotEmpty())
        runs.forEach { assertEquals("Times New Roman" to "24", it) }
        assertTrue(String(DocxXml.entries(docx).getValue("word/styles.xml")).contains("w:ascii=\"Times New Roman\""))
    }

    @Test
    fun `court heading, parties, and title are centred and bold`() {
        listOf("ONTARIO", "SUPERIOR COURT OF JUSTICE", "Alex Example", "Sam Sample", "STATEMENT OF CLAIM", "CLAIM").forEach {
            assertEquals("center" to true, paragraph(it).alignment to paragraph(it).bold, it)
        }
        assertEquals("right", paragraph("Plaintiff").alignment)
        assertEquals("right", paragraph("Defendant").alignment)
        assertTrue(paragraph(RULE_76_LINE).bold)
    }

    @Test
    fun `bracketed placeholders are kept whole and visible`() {
        val xml = DocxXml.documentXml(docx)

        listOf("[AMOUNT TO BE CONFIRMED]", "[CITY TO BE CONFIRMED]", "[DATE TO BE CONFIRMED]", ADDRESS_PLACEHOLDER).forEach {
            assertTrue(paragraphs.any { p -> p.text.contains(it) }, it)
        }
        assertFalse(xml.contains("w:vanish"), "No hidden text")
    }

    @Test
    fun `the lawyer block is left blank`() {
        val last = paragraphs.takeLast(SIGNATURE_LINES.size + 1).map { it.text }

        assertEquals(SIGNATURE_LINES + "Lawyer for the Plaintiff", last)
        assertTrue(paragraphs.none { it.text.contains("12345") }, "No LSO number")
    }

    @Test
    fun `a line break inside model text stays a break within its paragraph`() {
        val withBreak = buildForm14A(input.copy(materialFacts = listOf("First line.\nSecond line.")))

        val fact = DocxXml.paragraphs(renderForm14ADocx(withBreak)).single { it.text.startsWith("2.") }

        assertEquals("2.\tFirst line.\nSecond line.", fact.text)
    }

    @Test
    fun `the file is a well-formed DOCX package`() {
        val entries = DocxXml.entries(docx)

        assertTrue(entries.keys.containsAll(listOf("[Content_Types].xml", "_rels/.rels", "word/document.xml", "word/styles.xml")))
        XWPFDocument(ByteArrayInputStream(docx)).use { assertEquals(paragraphs.size, it.paragraphs.size) }
    }

    /**
     * Pinned DOCX text and layout, one paragraph per line (alignment, bold, indents, then the text with tabs and breaks
     * escaped). To regenerate after an intended change, run with `UPDATE_GOLDEN=true` and review the diff of
     * `src/test/resources/drafting/form14a-docx/`.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.clientintake.coreapi.drafting.Form14ATest#goldenCases")
    fun `golden DOCX text`(
        name: String,
        input: Form14AInput,
    ) {
        val file = File("src/test/resources/drafting/form14a-docx/$name.txt")
        val actual =
            DocxXml.paragraphs(renderForm14ADocx(buildForm14A(input))).joinToString("") { p ->
                val layout =
                    listOfNotNull(
                        p.alignment,
                        "bold".takeIf { p.bold },
                        p.left?.let { "left=$it" },
                        p.hanging?.let { "hanging=$it" },
                    ).joinToString(" ")
                "$layout | ${p.text.replace("\t", "\\t").replace("\n", "\\n")}\n"
            }
        if (System.getenv("UPDATE_GOLDEN") == "true") file.apply { parentFile.mkdirs() }.writeText(actual, Charsets.UTF_8)

        assertEquals(file.readText(Charsets.UTF_8), actual)
    }
}
