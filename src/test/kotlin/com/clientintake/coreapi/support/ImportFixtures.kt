package com.clientintake.coreapi.support

import com.clientintake.coreapi.conflicts.BYTE_ORDER_MARK
import org.apache.commons.csv.CSVFormat
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import java.io.ByteArrayOutputStream
import java.time.LocalDate

/**
 * Conflict import fixture files (PRI-24) in `src/test/resources/conflicts/import/`: synthetic `.csv` files. Each one's
 * `.xlsx` twin is built from it by [xlsx], typed the way Excel stores typed-in values, so every fixture runs through
 * both readers.
 */
object ImportFixtures {
    fun csv(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/conflicts/import/$name")) { "No fixture $name" }.use { it.readBytes() }

    /**
     * The same table as an .xlsx, at the same row numbers: below the header, YYYY-MM-DD dates are date cells and whole
     * numbers are number cells, as Excel stores them when typed; other values are text. Blank cells aren't written.
     */
    fun xlsx(csv: ByteArray): ByteArray =
        XSSFWorkbook().use { workbook ->
            val sheet = workbook.createSheet("Sheet1")
            val dateStyle = workbook.createCellStyle().apply { dataFormat = workbook.createDataFormat().getFormat("yyyy-mm-dd") }
            CSVFormat.RFC4180.parse(String(csv, Charsets.UTF_8).removePrefix(BYTE_ORDER_MARK).reader()).use { parser ->
                for (record in parser) {
                    val row = sheet.createRow(record.recordNumber.toInt() - 1)
                    record.forEachIndexed { i, value ->
                        if (value.isEmpty()) return@forEachIndexed
                        val cell = row.createCell(i)
                        val isData = record.recordNumber > 1
                        val date = if (isData && DATE.matches(value)) runCatching { LocalDate.parse(value) }.getOrNull() else null
                        when {
                            date != null -> {
                                cell.setCellValue(date)
                                cell.cellStyle = dateStyle
                            }
                            isData && WHOLE_NUMBER.matches(value) -> cell.setCellValue(value.toDouble())
                            else -> cell.setCellValue(value)
                        }
                    }
                }
            }
            ByteArrayOutputStream().also { workbook.write(it) }.toByteArray()
        }

    private val DATE = Regex("""\d{4}-\d{2}-\d{2}""")
    private val WHOLE_NUMBER = Regex("""[1-9]\d{0,8}""")
}
