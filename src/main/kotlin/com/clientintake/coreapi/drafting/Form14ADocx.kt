package com.clientintake.coreapi.drafting

import org.apache.poi.xwpf.usermodel.ParagraphAlignment
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTFonts
import java.io.ByteArrayOutputStream
import java.math.BigInteger

/** The media type of a `.docx` file. */
const val DOCX_CONTENT_TYPE = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"

private const val FONT = "Times New Roman"
private const val FONT_SIZE_POINTS = 12.0

// Lengths in twentieths of a point (twips): 1440 to the inch.
private const val INCH = 1440
private const val PAGE_WIDTH = 12240 // US Letter, 8.5 in
private const val PAGE_HEIGHT = 15840 // 11 in
private const val LINE_GAP = 240 // one blank 12 pt line after a paragraph
private const val ITEM_GAP = 120

/**
 * Renders [doc] as a Word document (PRI-31): Times New Roman 12 pt on US Letter with one-inch margins, the court
 * heading and title block centred, numbered claim paragraphs, lettered relief, and the lawyer block left blank (the
 * AI never signs).
 *
 * Every non-blank line of [renderForm14AText] is one paragraph here, with the same words in the same order (a line
 * break inside model text stays a break within its paragraph). Only the layout differs: alignment and indents instead
 * of spaces, a tab after paragraph numbers and letters. Paragraph numbers and letters are literal text (not Word list
 * numbering), so they are exactly the stored body's. No DRAFT label: only certified drafts are downloaded.
 *
 * A separate renderer from the text one, so another format (e.g. PDF, an open decision) can be added the same way.
 */
fun renderForm14ADocx(doc: Form14A): ByteArray =
    XWPFDocument().use { docx ->
        DocxWriter(docx).write(doc)
        ByteArrayOutputStream().also { docx.write(it) }.toByteArray()
    }

private class DocxWriter(
    private val docx: XWPFDocument,
) {
    fun write(doc: Form14A) {
        setUpPage()
        titleBlock(doc.titleBlock)
        notice(doc.noticeToDefendant)
        claim(doc.claim)
        signature(doc.signatureBlock)
    }

    private fun setUpPage() {
        docx.createStyles().setDefaultFonts(
            CTFonts.Factory.newInstance().apply {
                ascii = FONT
                hAnsi = FONT
                cs = FONT
                eastAsia = FONT
            },
        )
        val section = docx.document.body.addNewSectPr()
        section.addNewPgSz().apply {
            w = BigInteger.valueOf(PAGE_WIDTH.toLong())
            h = BigInteger.valueOf(PAGE_HEIGHT.toLong())
        }
        section.addNewPgMar().apply {
            top = BigInteger.valueOf(INCH.toLong())
            bottom = BigInteger.valueOf(INCH.toLong())
            left = BigInteger.valueOf(INCH.toLong())
            right = BigInteger.valueOf(INCH.toLong())
        }
    }

    private fun titleBlock(title: TitleBlock) {
        title.court.forEachIndexed { i, line ->
            paragraph(line, ParagraphAlignment.CENTER, bold = true, after = if (i == title.court.lastIndex) LINE_GAP else 0)
        }
        paragraph(COURT_FILE_LINE, ParagraphAlignment.RIGHT)
        paragraph(BETWEEN_LINE)
        parties(title.plaintiffs, title.plaintiffLabel)
        paragraph(AND_LINE, ParagraphAlignment.CENTER)
        parties(title.defendants, title.defendantLabel)
        paragraph(RULE, ParagraphAlignment.CENTER, after = 0)
        paragraph(title.documentTitle, ParagraphAlignment.CENTER, bold = true, after = 0)
        paragraph(RULE, ParagraphAlignment.CENTER)
    }

    private fun parties(
        names: List<String>,
        label: String,
    ) {
        names.forEach { paragraph(it, ParagraphAlignment.CENTER, bold = true, after = 0) }
        paragraph(label, ParagraphAlignment.RIGHT)
    }

    private fun notice(notice: NoticeToDefendant) {
        paragraph(notice.heading, bold = true)
        notice.paragraphs.forEach { paragraph(it, ParagraphAlignment.BOTH) }
        notice.simplifiedProcedure?.let { paragraph(it, ParagraphAlignment.BOTH, bold = true) }
        paragraph(listOf(DATE_LINE, ISSUED_BY_LINE), after = 0, keepNext = true)
        paragraph(LOCAL_REGISTRAR_LINE, left = 4 * INCH, after = 0, keepNext = true)
        paragraph(COURT_OFFICE_LINE, left = 3 * INCH)
        notice.recipients.forEachIndexed { i, recipient ->
            paragraph(listOf(if (i == 0) TO_LABEL else AND_TO_LABEL, recipient), left = INCH, hanging = INCH, after = 0, keepNext = true)
            paragraph(ADDRESS_PLACEHOLDER, left = INCH, after = if (i == notice.recipients.lastIndex) LINE_GAP else ITEM_GAP)
        }
    }

    private fun claim(claim: Claim) {
        paragraph(RULE, ParagraphAlignment.CENTER, after = 0)
        paragraph(claim.heading, ParagraphAlignment.CENTER, bold = true)
        claim.paragraphs.forEach { claimParagraph ->
            val numbered = listOf("${claimParagraph.number}.", claimParagraph.text)
            paragraph(numbered, ParagraphAlignment.BOTH, left = INCH / 2, hanging = INCH / 2)
            claimParagraph.items.forEachIndexed { i, item ->
                paragraph(
                    listOf("(${item.letter})", "${item.text};"),
                    ParagraphAlignment.BOTH,
                    left = INCH,
                    hanging = INCH / 2,
                    after = if (i == claimParagraph.items.lastIndex) LINE_GAP else ITEM_GAP,
                )
            }
        }
        paragraph(claim.placeOfTrial, ParagraphAlignment.BOTH, keepNext = true)
    }

    private fun signature(signature: SignatureBlock) {
        paragraph(DATE_LINE, after = 2 * LINE_GAP, keepNext = true)
        SIGNATURE_LINES.forEach { paragraph(it, left = 3 * INCH, after = 0, keepNext = true) }
        paragraph(signature.lawyerFor, left = 3 * INCH, after = 0)
    }

    private fun paragraph(
        text: String,
        alignment: ParagraphAlignment = ParagraphAlignment.LEFT,
        bold: Boolean = false,
        left: Int = 0,
        hanging: Int = 0,
        after: Int = LINE_GAP,
        keepNext: Boolean = false,
    ) = paragraph(listOf(text), alignment, bold, left, hanging, after, keepNext)

    /**
     * One paragraph of [parts] separated by tabs. Line breaks inside a part (model text may hold them) are kept. Each
     * text, tab, and break is its own run, so they stay in order in the XML. [keepNext] keeps it on the same page as
     * the next paragraph, so a block (registrar, recipient, signature) isn't split.
     */
    private fun paragraph(
        parts: List<String>,
        alignment: ParagraphAlignment = ParagraphAlignment.LEFT,
        bold: Boolean = false,
        left: Int = 0,
        hanging: Int = 0,
        after: Int = LINE_GAP,
        keepNext: Boolean = false,
    ) {
        val paragraph = docx.createParagraph()
        paragraph.alignment = alignment
        if (left > 0) paragraph.indentationLeft = left
        if (hanging > 0) paragraph.indentationHanging = hanging
        paragraph.spacingBefore = 0
        paragraph.spacingAfter = after
        if (keepNext) paragraph.isKeepNext = true

        fun run() =
            paragraph.createRun().apply {
                fontFamily = FONT
                setFontSize(FONT_SIZE_POINTS)
                if (bold) isBold = true
            }

        parts.forEachIndexed { i, part ->
            if (i > 0) run().addTab()
            part.replace("\r", "").split('\n').forEachIndexed { j, line ->
                if (j > 0) run().addBreak()
                if (line.isNotEmpty()) run().setText(line)
            }
        }
    }
}
