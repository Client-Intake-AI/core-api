package com.clientintake.coreapi.conflicts

import com.clientintake.coreapi.db.jooq.enums.ConflictEntityType
import com.clientintake.coreapi.db.jooq.enums.ConflictMatterStatus
import com.clientintake.coreapi.db.jooq.enums.ConflictRelationship
import com.clientintake.coreapi.error.ApiException
import com.clientintake.coreapi.error.FieldError
import io.micronaut.http.HttpStatus
import io.micronaut.json.tree.JsonNode
import org.apache.commons.csv.CSVFormat
import org.apache.poi.ss.usermodel.Cell
import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.ss.usermodel.DataFormatter
import org.apache.poi.ss.usermodel.DateUtil
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.jooq.EnumType
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale

/** A column of the import file and the template (LLD §8.5), with the entry field it fills. */
enum class ImportColumn(
    val header: String,
    val field: ConflictRecordField,
    val required: Boolean = false,
    /** The values a dropdown column accepts. The file holds their labels ([choiceLabel]); literals are accepted too. */
    val choices: List<EnumType>? = null,
) {
    NAME("Name", ConflictRecordField.NAME, required = true),
    ENTITY_TYPE("Entity type", ConflictRecordField.ENTITY_TYPE, choices = ConflictEntityType.entries),
    RELATIONSHIP("Relationship", ConflictRecordField.RELATIONSHIP, required = true, choices = ConflictRelationship.entries),
    FILE_NUMBER("File number / matter", ConflictRecordField.FILE_NUMBER),
    MATTER_STATUS("Matter status", ConflictRecordField.MATTER_STATUS, choices = ConflictMatterStatus.entries),
    DATE_OPENED("Date opened", ConflictRecordField.DATE_OPENED),
    DATE_CLOSED("Date closed", ConflictRecordField.DATE_CLOSED),
    RESPONSIBLE_LAWYER("Responsible lawyer", ConflictRecordField.RESPONSIBLE_LAWYER),
    ALIASES("Also known as", ConflictRecordField.ALIASES),
    NOTES("Notes", ConflictRecordField.NOTES),
}

/** How a choice appears in the file: `current_client` is "Current client". */
fun choiceLabel(value: EnumType): String = value.literal.replace('_', ' ').replaceFirstChar { it.uppercase() }

/** Aliases share one cell, separated by semicolons. */
const val ALIAS_SEPARATOR = ';'

/** Excel's "CSV UTF-8" starts with one. */
const val BYTE_ORDER_MARK = "\uFEFF"

/** A data row: its row number in the spreadsheet (the header is row 1) and its non-blank cells, trimmed. */
class ImportRow(
    val number: Int,
    val cells: Map<ImportColumn, String>,
) {
    // Cells are client data (CLAUDE.md rule 1).
    override fun toString() = "ImportRow(number=$number)"
}

/** A parsed import file: the known columns it has (others are ignored) and its non-blank rows. */
class ImportFile(
    val columns: Set<ImportColumn>,
    val rows: List<ImportRow>,
) {
    override fun toString() = "ImportFile(columns=$columns, rows=${rows.size})"
}

/** A whole-file problem: nothing in the file is imported. Messages name columns and limits, never cell values. */
private fun invalidFile(
    message: String,
    fields: List<FieldError>? = null,
): Nothing = throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_FILE", message, fields)

/** A row as read: its spreadsheet row number and its cells by position (null when blank). */
private class RawRow(
    val number: Int,
    val cells: List<String?>,
)

/**
 * Reads an .xlsx (first sheet) or a UTF-8 .csv, by [filename]'s extension. Row 1 holds the headers, matched to
 * [ImportColumn] ignoring case and extra spaces; unknown columns are ignored. Rows blank in every known column are
 * skipped. Both formats give the same [ImportFile] for the same content.
 *
 * Throws 422 `INVALID_FILE` for an unknown type, an unreadable file, a missing required or repeated column, no rows,
 * or more than [maxRows] rows.
 */
fun parseImportFile(
    filename: String,
    bytes: ByteArray,
    maxRows: Int,
): ImportFile {
    val raw =
        when (filename.substringAfterLast('.', "").lowercase()) {
            "xlsx" -> xlsxRows(bytes)
            "csv" -> csvRows(bytes)
            else -> invalidFile("The file must be an Excel workbook (.xlsx) or a CSV file (.csv)")
        }
    val header = raw.firstOrNull()?.takeIf { it.number == 1 } ?: invalidFile("Row 1 must hold the column headers")
    val positions = columnPositions(header.cells)
    val rows =
        raw
            .drop(1)
            .map { row ->
                val cells = positions.mapNotNull { (column, i) -> row.cells.getOrNull(i)?.let { column to it } }.toMap()
                ImportRow(row.number, cells)
            }.filter { it.cells.isNotEmpty() }
    if (rows.isEmpty()) invalidFile("The file has no rows to import")
    if (rows.size > maxRows) invalidFile("The file has more than $maxRows rows. Split it into smaller files.")
    return ImportFile(positions.keys, rows)
}

private fun columnPositions(headers: List<String?>): Map<ImportColumn, Int> {
    fun key(text: String) = text.trim().replace(Regex("\\s+"), " ").lowercase()
    val byKey = ImportColumn.entries.associateBy { key(it.header) }
    val positions = mutableMapOf<ImportColumn, Int>()
    headers.forEachIndexed { i, text ->
        val column = text?.let { byKey[key(it)] } ?: return@forEachIndexed
        if (positions.put(column, i) != null) invalidFile("The column \"${column.header}\" appears more than once")
    }
    val missing = ImportColumn.entries.filter { it.required && it !in positions }
    if (missing.isNotEmpty()) {
        invalidFile(
            "The file is missing required columns: ${missing.joinToString { it.header }}",
            missing.map { FieldError(it.header, "is a required column") },
        )
    }
    return positions
}

private fun cellText(value: String?): String? = value?.trim()?.ifEmpty { null }

/** RFC 4180 CSV in UTF-8, with or without a byte order mark. Blank lines count as rows, as in a spreadsheet. */
private fun csvRows(bytes: ByteArray): List<RawRow> {
    val text =
        try {
            Charsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
                .removePrefix(BYTE_ORDER_MARK)
        } catch (_: CharacterCodingException) {
            invalidFile("A .csv file must be saved as UTF-8 (in Excel: \"CSV UTF-8\")")
        }
    return try {
        CSVFormat.RFC4180.parse(text.reader()).use { parser ->
            parser.map { record -> RawRow(record.recordNumber.toInt(), record.toList().map(::cellText)) }
        }
    } catch (_: Exception) {
        // commons-csv reports malformed quoting as an unchecked exception; its message may quote the file.
        invalidFile("The .csv file can't be read. Check that quoted values are closed.")
    }
}

private fun xlsxRows(bytes: ByteArray): List<RawRow> =
    try {
        // POI refuses zip bombs (ZipSecureFile's inflation ratio and entry size limits) while opening.
        XSSFWorkbook(ByteArrayInputStream(bytes)).use { workbook ->
            val formatter = DataFormatter(Locale.ROOT)
            workbook.getSheetAt(0).map { row ->
                RawRow(
                    row.rowNum + 1,
                    (0 until maxOf(row.lastCellNum.toInt(), 0)).map {
                        row.getCell(it)?.let { c ->
                            cellText(c, formatter)
                        }
                    },
                )
            }
        }
    } catch (_: Exception) {
        // Not a workbook, corrupt, or no sheet. POI's messages are not returned.
        invalidFile("The .xlsx file can't be read. Save it again from Excel and retry.")
    }

/**
 * A cell as the text a .csv export of it would hold: dates as YYYY-MM-DD, numbers as displayed, formulas by their
 * last computed value. Error and blank cells are blank.
 */
private fun cellText(
    cell: Cell,
    formatter: DataFormatter,
): String? {
    val type = if (cell.cellType == CellType.FORMULA) cell.cachedFormulaResultType else cell.cellType
    val text =
        when (type) {
            CellType.STRING -> cell.stringCellValue
            CellType.NUMERIC ->
                if (DateUtil.isCellDateFormatted(cell)) {
                    cell.localDateTimeCellValue.toLocalDate().toString()
                } else {
                    formatter.formatRawCellContents(
                        cell.numericCellValue,
                        cell.cellStyle.dataFormat.toInt(),
                        cell.cellStyle.dataFormatString,
                    )
                }
            CellType.BOOLEAN -> cell.booleanCellValue.toString().uppercase()
            else -> null
        }
    return cellText(text)
}

/**
 * The row as a conflict record body for [applyConflictRecordBody], so imported and hand-entered entries follow the
 * same rules. Columns absent from the file are absent from the body (the entry keeps its value); a blank cell is
 * `null` (clears it). A dropdown value that isn't a known label or literal is left out of the body and returned as an
 * error, with the labels in its message.
 */
internal fun ImportRow.toRecordBody(columns: Set<ImportColumn>): Pair<JsonNode, List<FieldError>> {
    val errors = mutableListOf<FieldError>()
    val fields = mutableMapOf<String, JsonNode>()
    for (column in columns) {
        val value = cells[column]
        val choices = column.choices
        fields[column.field.json] =
            when {
                value == null -> JsonNode.nullNode()
                choices != null -> {
                    val choice =
                        choices.firstOrNull {
                            value.equals(choiceLabel(it), ignoreCase = true) ||
                                value.equals(it.literal, ignoreCase = true)
                        }
                    if (choice == null) {
                        errors += FieldError(column.header, "must be one of ${choices.joinToString { choiceLabel(it) }}")
                        continue
                    }
                    JsonNode.createStringNode(choice.literal)
                }
                column == ImportColumn.ALIASES ->
                    JsonNode.createArrayNode(
                        value
                            .split(ALIAS_SEPARATOR)
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .map { JsonNode.createStringNode(it) },
                    )
                else -> JsonNode.createStringNode(value)
            }
    }
    return JsonNode.createObjectNode(fields) to errors
}

/**
 * [applyConflictRecordBody] on a row's [body], with its field errors renamed to the file's column headers (an alias
 * error is reported on "Also known as"). Columns in [skip] already have an error and get no second one.
 */
internal fun validateRow(
    body: JsonNode,
    base: ConflictRecordValues,
    skip: List<FieldError> = emptyList(),
): Pair<ConflictRecordValues?, List<FieldError>> {
    val values =
        try {
            applyConflictRecordBody(body, base)
        } catch (e: ApiException) {
            val byJson = ImportColumn.entries.associateBy { it.field.json }
            val errors =
                e.fields
                    .orEmpty()
                    .map { FieldError(byJson.getValue(it.field.substringBefore('[')).header, it.message) }
                    .filter { error -> skip.none { it.field == error.field } }
            return null to (skip + errors).distinct()
        }
    return (if (skip.isEmpty()) values else null) to skip
}
