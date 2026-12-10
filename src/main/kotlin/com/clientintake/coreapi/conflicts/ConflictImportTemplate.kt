package com.clientintake.coreapi.conflicts

import org.apache.poi.ss.util.CellRangeAddressList
import org.apache.poi.xssf.usermodel.XSSFDataValidationHelper
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import java.io.ByteArrayOutputStream

const val XLSX_CONTENT_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
const val TEMPLATE_FILENAME = "conflict-list-template.xlsx"
const val TEMPLATE_SHEET = "Conflict list"

/** The template's example row: synthetic, showing each column's format. */
val TEMPLATE_EXAMPLE: Map<ImportColumn, String> =
    mapOf(
        ImportColumn.NAME to "Example Holdings Inc.",
        ImportColumn.ENTITY_TYPE to "Organization",
        ImportColumn.RELATIONSHIP to "Adverse party",
        ImportColumn.FILE_NUMBER to "2024-001",
        ImportColumn.MATTER_STATUS to "Open",
        ImportColumn.DATE_OPENED to "2024-01-15",
        ImportColumn.RESPONSIBLE_LAWYER to "A. Lawyer",
        ImportColumn.ALIASES to "Example Holdings; EHI",
        ImportColumn.NOTES to "Example row: replace or delete it before uploading",
    )

/**
 * The import template (.xlsx): one sheet with the [ImportColumn] headers (bold, frozen), the [TEMPLATE_EXAMPLE] row,
 * and dropdowns of the choice labels on Entity type, Relationship, and Matter status for [rows] data rows (Excel refuses
 * other values there). Every column is formatted as text, so Excel keeps typed dates as YYYY-MM-DD and file numbers'
 * leading zeros.
 */
fun conflictImportTemplate(rows: Int): ByteArray =
    XSSFWorkbook().use { workbook ->
        val sheet = workbook.createSheet(TEMPLATE_SHEET)
        val text = workbook.createCellStyle().apply { dataFormat = workbook.createDataFormat().getFormat("@") }
        val bold =
            workbook.createCellStyle().apply {
                cloneStyleFrom(text)
                setFont(workbook.createFont().apply { bold = true })
            }
        val header = sheet.createRow(0)
        val example = sheet.createRow(1)
        val validations = XSSFDataValidationHelper(sheet)
        ImportColumn.entries.forEachIndexed { i, column ->
            sheet.setDefaultColumnStyle(i, text)
            sheet.setColumnWidth(i, maxOf(column.header.length, TEMPLATE_EXAMPLE[column]?.length ?: 0, 12) * 300)
            header.createCell(i).apply {
                setCellValue(column.header)
                cellStyle = bold
            }
            TEMPLATE_EXAMPLE[column]?.let { value ->
                example.createCell(i).apply {
                    setCellValue(value)
                    cellStyle = text
                }
            }
            val choices = column.choices ?: return@forEachIndexed
            val constraint = validations.createExplicitListConstraint(choices.map(::choiceLabel).toTypedArray())
            sheet.addValidationData(
                validations.createValidation(constraint, CellRangeAddressList(1, rows, i, i)).apply {
                    // For XSSF, true shows the dropdown arrow (the name comes from the older .xls API).
                    suppressDropDownArrow = true
                    showErrorBox = true
                    createErrorBox(column.header, "Pick a value from the list.")
                },
            )
        }
        sheet.createFreezePane(0, 1)
        ByteArrayOutputStream().also { workbook.write(it) }.toByteArray()
    }
