package com.clientintake.coreapi.drafting

import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

private const val W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"

/** `w:val` values that turn a toggle property such as `w:b` off. */
private val OFF = setOf("false", "0", "off")

/** A paragraph of a DOCX as read from its XML: text (tabs as `\t`, breaks as `\n`) and layout. */
data class DocxParagraph(
    val text: String,
    val alignment: String?,
    val bold: Boolean,
    val left: Int?,
    val hanging: Int?,
    /** `ascii` font and size (half-points) of each run. */
    val runFonts: List<Pair<String?, String?>>,
)

/**
 * Reads a DOCX without POI: unzips `word/document.xml` and walks its body paragraphs, so tests check the XML Word and
 * LibreOffice open, not POI's view of it.
 */
object DocxXml {
    fun entries(docx: ByteArray): Map<String, ByteArray> =
        ZipInputStream(ByteArrayInputStream(docx)).use { zip ->
            generateSequence { zip.nextEntry }.associate { it.name to zip.readAllBytes() }
        }

    fun documentXml(docx: ByteArray): String = String(entries(docx).getValue("word/document.xml"), Charsets.UTF_8)

    fun paragraphs(docx: ByteArray): List<DocxParagraph> {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val xml = factory.newDocumentBuilder().parse(ByteArrayInputStream(documentXml(docx).toByteArray()))
        val body = xml.getElementsByTagNameNS(W, "body").item(0) as Element
        return body.children("p").map { p ->
            val pPr = p.children("pPr").firstOrNull()
            val ind = pPr?.children("ind")?.firstOrNull()
            val runs = p.children("r")
            val text = StringBuilder()
            runs.forEach { r ->
                r.childElements().forEach {
                    when (it.localName) {
                        "t" -> text.append(it.textContent)
                        "tab" -> text.append('\t')
                        "br" -> text.append('\n')
                    }
                }
            }
            DocxParagraph(
                text = text.toString(),
                alignment = pPr?.children("jc")?.firstOrNull()?.attr("val"),
                bold = runs.any { r -> r.children("rPr").any { rPr -> rPr.children("b").any { it.attr("val") !in OFF } } },
                left = ind?.attr("left")?.toInt(),
                hanging = ind?.attr("hanging")?.toInt(),
                runFonts =
                    runs.map { r ->
                        val rPr = r.children("rPr").firstOrNull()
                        rPr?.children("rFonts")?.firstOrNull()?.attr("ascii") to rPr?.children("sz")?.firstOrNull()?.attr("val")
                    },
            )
        }
    }

    /** The non-blank lines of [paragraphs], whitespace runs collapsed: comparable with the text body's lines. */
    fun lines(paragraphs: List<DocxParagraph>): List<String> = normalizedLines(paragraphs.joinToString("\n") { it.text })

    /** [text]'s non-blank lines with each run of whitespace (spaces, tabs) collapsed to one space. */
    fun normalizedLines(text: String): List<String> =
        text.lines().map { it.trim().replace(Regex("""\s+"""), " ") }.filter { it.isNotEmpty() }

    private fun Element.childElements(): List<Element> = (0 until childNodes.length).map { childNodes.item(it) }.filterIsInstance<Element>()

    private fun Element.children(name: String) = childElements().filter { it.namespaceURI == W && it.localName == name }

    private fun Element.attr(name: String): String? = getAttributeNS(W, name).ifEmpty { null }
}
