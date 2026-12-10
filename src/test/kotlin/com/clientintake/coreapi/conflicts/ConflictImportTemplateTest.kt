package com.clientintake.coreapi.conflicts

import org.apache.poi.ss.usermodel.DataValidationConstraint.ValidationType
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The import template (.xlsx), read back with POI. */
class ConflictImportTemplateTest {
    private val bytes = conflictImportTemplate(ROWS)

    private fun <T> workbook(block: (XSSFWorkbook) -> T): T = XSSFWorkbook(bytes.inputStream()).use(block)

    @Test
    fun `the template has the LLD columns in order and the example row`() {
        workbook { workbook ->
            val sheet = workbook.getSheet(TEMPLATE_SHEET)
            val header = sheet.getRow(0)
            assertEquals(
                listOf(
                    "Name",
                    "Entity type",
                    "Relationship",
                    "File number / matter",
                    "Matter status",
                    "Date opened",
                    "Date closed",
                    "Responsible lawyer",
                    "Also known as",
                    "Notes",
                ),
                (0 until header.lastCellNum).map { header.getCell(it).stringCellValue },
            )
            val headerFont = header.getCell(0).cellStyle.font
            assertTrue(headerFont.bold)
            assertEquals(1, sheet.paneInformation.horizontalSplitPosition.toInt(), "header row frozen")
            assertEquals(1, sheet.lastRowNum, "one example row")
        }
    }

    @Test
    fun `entity type, relationship, and matter status have dropdowns of their labels`() {
        val dropdowns =
            workbook { workbook ->
                workbook.getSheet(TEMPLATE_SHEET).dataValidations.associate { validation ->
                    val range = validation.regions.cellRangeAddresses.single()
                    assertEquals(1 to ROWS, range.firstRow to range.lastRow, "data rows below the header")
                    assertEquals(ValidationType.LIST, validation.validationConstraint.validationType)
                    assertTrue(validation.showErrorBox, "other values refused")
                    range.firstColumn to validation.validationConstraint.explicitListValues.toList()
                }
            }

        assertEquals(
            mapOf(
                ImportColumn.ENTITY_TYPE.ordinal to listOf("Individual", "Organization"),
                ImportColumn.RELATIONSHIP.ordinal to listOf("Current client", "Former client", "Adverse party", "Related party"),
                ImportColumn.MATTER_STATUS.ordinal to listOf("Open", "Closed"),
            ),
            dropdowns,
        )
    }

    @Test
    fun `the template imports as one valid row`() {
        val file = parseImportFile(TEMPLATE_FILENAME, bytes, ROWS)

        assertEquals(ImportColumn.entries.toSet(), file.columns)
        assertEquals(TEMPLATE_EXAMPLE, file.rows.single().cells)
        assertEquals(ImportOutcome.ADD, planImport(file, emptyList()).single().outcome)
    }

    companion object {
        private const val ROWS = 500
    }
}
