package com.clientintake.coreapi.conflicts

import com.clientintake.coreapi.db.jooq.enums.ConflictEntityType
import com.clientintake.coreapi.db.jooq.enums.ConflictMatterStatus
import com.clientintake.coreapi.db.jooq.enums.ConflictRelationship
import com.clientintake.coreapi.db.jooq.tables.records.ConflictRecordRecord
import com.clientintake.coreapi.error.ApiException
import com.clientintake.coreapi.error.FieldError
import com.clientintake.coreapi.support.ImportFixtures
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.LocalDate
import java.util.UUID

/** Reading import files ([parseImportFile]) and deciding each row's outcome ([planImport]). No database. */
class ConflictImportPlanTest {
    private fun csv(text: String) = parseImportFile("list.csv", text.toByteArray(), MAX_ROWS)

    private fun fixture(
        name: String,
        format: String,
    ): ImportFile {
        val csv = ImportFixtures.csv(name)
        return if (format ==
            "csv"
        ) {
            parseImportFile(name, csv, MAX_ROWS)
        } else {
            parseImportFile("list.xlsx", ImportFixtures.xlsx(csv), MAX_ROWS)
        }
    }

    private fun invalidFile(block: () -> Unit): ApiException {
        val e = assertThrows<ApiException>(block)
        assertEquals(422, e.status.code)
        assertEquals("INVALID_FILE", e.code)
        return e
    }

    private fun record(
        name: String,
        relationship: ConflictRelationship = ConflictRelationship.ADVERSE_PARTY,
        fileNumber: String? = null,
        configure: ConflictRecordRecord.() -> Unit = {},
    ) = ConflictRecordRecord().apply {
        id = UUID.randomUUID()
        this.name = name
        normalizedName = normalizeName(name)
        this.relationship = relationship
        this.fileNumber = fileNumber
        aliases = emptyArray()
        configure()
    }

    private fun List<PlannedRow>.outcomes() = map { it.number to it.outcome }

    // Reading files

    @ParameterizedTest
    @ValueSource(strings = ["csv", "xlsx"])
    fun `reads every non-blank row with its spreadsheet row number, ignoring unknown columns`(format: String) {
        val file = fixture("valid.csv", format)

        assertEquals(ImportColumn.entries.toSet(), file.columns)
        assertEquals(listOf(2, 3, 4, 6), file.rows.map { it.number })
        val jane = file.rows[1].cells
        assertEquals("12345", jane[ImportColumn.FILE_NUMBER])
        assertEquals("2023-02-01", jane[ImportColumn.DATE_OPENED])
        assertNull(jane[ImportColumn.NOTES])
        assertEquals("Note with \"quotes\"\nand a line break", file.rows[2].cells[ImportColumn.NOTES])
    }

    @ParameterizedTest
    @ValueSource(strings = ["valid.csv", "row-errors.csv"])
    fun `csv and xlsx give identical results`(name: String) {
        val existing = listOf(record("Northgate Property Management", fileNumber = "F-100"))
        val csv = fixture(name, "csv")
        val xlsx = fixture(name, "xlsx")

        assertEquals(csv.columns, xlsx.columns)
        assertEquals(csv.rows.map { it.number to it.cells }, xlsx.rows.map { it.number to it.cells })

        fun summary(file: ImportFile) =
            planImport(file, existing).map { listOf(it.number, it.outcome, it.values, it.changedFields, it.errors) }
        assertEquals(summary(csv), summary(xlsx))
    }

    @Test
    fun `headers match ignoring case and extra spaces`() {
        val file = csv("  NAME ,relationship,file   number / MATTER\nJane Sample,Adverse party,F-1\n")

        assertEquals(setOf(ImportColumn.NAME, ImportColumn.RELATIONSHIP, ImportColumn.FILE_NUMBER), file.columns)
        assertEquals("F-1", file.rows.single().cells[ImportColumn.FILE_NUMBER])
    }

    @ParameterizedTest
    @ValueSource(strings = ["csv", "xlsx"])
    fun `missing required columns fail the whole file, naming them`(format: String) {
        val e = invalidFile { fixture("missing-columns.csv", format) }

        assertEquals("The file is missing required columns: Name, Relationship", e.message)
        assertEquals(listOf(FieldError("Name", "is a required column"), FieldError("Relationship", "is a required column")), e.fields)
    }

    @Test
    fun `a repeated column fails the whole file`() {
        val e = invalidFile { csv("Name,Relationship,name\nJane,Adverse party,Jane\n") }

        assertEquals("The column \"Name\" appears more than once", e.message)
    }

    @Test
    fun `a byte order mark is ignored`() {
        assertEquals(1, csv("${BYTE_ORDER_MARK}Name,Relationship\nJane Sample,Adverse party\n").rows.size)
    }

    @Test
    fun `a file without rows, or with more rows than allowed, fails`() {
        invalidFile { csv("Name,Relationship\n,\n\n") }
        invalidFile { csv("") }
        val e = invalidFile { parseImportFile("list.csv", "Name,Relationship\nA,Adverse party\nB,Adverse party\n".toByteArray(), 1) }

        assertEquals("The file has more than 1 rows. Split it into smaller files.", e.message)
    }

    @Test
    fun `unsupported or unreadable files fail`() {
        invalidFile { parseImportFile("list.xls", byteArrayOf(1, 2, 3), MAX_ROWS) }
        invalidFile { parseImportFile("list", "Name,Relationship\n".toByteArray(), MAX_ROWS) }
        invalidFile { parseImportFile("list.xlsx", "Name,Relationship\nA,Adverse party\n".toByteArray(), MAX_ROWS) }
        invalidFile { parseImportFile("list.csv", byteArrayOf(0x4e, 0x61, 0xff.toByte(), 0xfe.toByte()), MAX_ROWS) }
        invalidFile { csv("Name,Relationship\n\"Unclosed,Adverse party\n") }
    }

    // Row outcomes

    @ParameterizedTest
    @ValueSource(strings = ["csv", "xlsx"])
    fun `each row error has a message on its column, without the value`(format: String) {
        val rows = planImport(fixture("row-errors.csv", format), emptyList())

        val errors = rows.associate { it.number to it.errors }
        assertEquals(listOf(FieldError("Name", "is required")), errors[2])
        assertEquals(
            listOf(FieldError("Relationship", "must be one of Current client, Former client, Adverse party, Related party")),
            errors[3],
        )
        assertEquals(listOf(FieldError("Date opened", "must be a date in YYYY-MM-DD format")), errors[4])
        assertEquals(listOf(FieldError("Date opened", "must be a date in YYYY-MM-DD format")), errors[5])
        assertEquals(listOf(FieldError("Date closed", "must not be before dateOpened")), errors[6])
        assertEquals(emptyList<FieldError>(), errors[7])
        assertEquals(listOf(FieldError("Name", "repeats row 7 (same name, relationship, and file number)")), errors[8])
        assertEquals(listOf(FieldError("Relationship", "is required")), errors[10])
        assertEquals(
            (2..6).map { it to ImportOutcome.ERROR } + listOf(7 to ImportOutcome.ADD, 8 to ImportOutcome.ERROR, 10 to ImportOutcome.ERROR),
            rows.outcomes(),
        )
    }

    @Test
    fun `labels and literals are accepted in any case, and aliases are split on semicolons`() {
        val rows = planImport(fixture("valid.csv", "csv"), emptyList())

        val northgate = rows[0].values!!
        assertEquals(ConflictEntityType.ORGANIZATION, northgate.entityType)
        assertEquals(ConflictRelationship.ADVERSE_PARTY, northgate.relationship)
        assertEquals(ConflictMatterStatus.OPEN, northgate.matterStatus)
        assertEquals(LocalDate.of(2024, 1, 15), northgate.dateOpened)
        assertEquals(listOf("Northgate PM", "NPM"), northgate.aliases)
        assertEquals(ConflictRelationship.CURRENT_CLIENT, rows[1].values!!.relationship)
        assertEquals(listOf("Riverside", "RH Group"), rows[2].values!!.aliases)
        assertEquals(ConflictRelationship.FORMER_CLIENT, rows[3].values!!.relationship)
        assertEquals(List(4) { ImportOutcome.ADD }, rows.map { it.outcome })
    }

    @Test
    fun `rows match active entries on normalized name, relationship, and file number`() {
        val acme = record("Acme Ltd.", fileNumber = "F-1")
        val rows =
            planImport(
                csv(
                    """
                    Name,Relationship,File number / matter
                    ACME LIMITED,Adverse party,F-1
                    Acme,Related party,F-1
                    Acme,Adverse party,F-2
                    Acme,Adverse party,
                    """.trimIndent(),
                ),
                listOf(acme),
            )

        assertEquals(acme.id, rows[0].recordId)
        assertEquals(ImportOutcome.UPDATE, rows[0].outcome)
        assertEquals(listOf(ConflictRecordField.NAME), rows[0].changedFields)
        assertEquals(List(3) { ImportOutcome.ADD }, rows.drop(1).map { it.outcome })
    }

    @Test
    fun `a matching row with the entry's values is unchanged, and a different value is an update`() {
        val existing =
            record("Jane Sample", ConflictRelationship.FORMER_CLIENT, "F-9") {
                notes = "Old note"
                aliases = arrayOf("J. Sample")
            }
        val rows =
            planImport(
                csv("Name,Relationship,File number / matter,Notes,Also known as\nJane Sample,Former client,F-9,Old note,J. Sample\n"),
                listOf(existing),
            ) +
                planImport(
                    csv("Name,Relationship,File number / matter,Notes,Also known as\nJane Sample,Former client,F-9,New note,J. Sample\n"),
                    listOf(existing),
                )

        assertEquals(listOf(ImportOutcome.UNCHANGED, ImportOutcome.UPDATE), rows.map { it.outcome })
        assertEquals(listOf(ConflictRecordField.NOTES), rows[1].changedFields)
        assertEquals("New note", rows[1].values!!.notes)
    }

    @Test
    fun `a column the file lacks keeps the entry's value, and a blank cell clears it`() {
        val existing =
            record("Jane Sample") {
                notes = "Kept"
                responsibleLawyer = "A. Lawyer"
            }
        val row =
            planImport(csv("Name,Relationship,Responsible lawyer\nJane Sample,Adverse party,\n"), listOf(existing)).single()

        assertEquals(ImportOutcome.UPDATE, row.outcome)
        assertEquals(listOf(ConflictRecordField.RESPONSIBLE_LAWYER), row.changedFields)
        assertEquals("Kept", row.values!!.notes)
        assertNull(row.values!!.responsibleLawyer)
    }

    @Test
    fun `an update is checked against the entry's other values`() {
        val existing = record("Jane Sample") { dateOpened = LocalDate.of(2024, 6, 1) }
        val row = planImport(csv("Name,Relationship,Date closed\nJane Sample,Adverse party,2024-01-01\n"), listOf(existing)).single()

        assertEquals(ImportOutcome.ERROR, row.outcome)
        assertEquals(listOf(FieldError("Date closed", "must not be before dateOpened")), row.errors)
    }

    @Test
    fun `alias errors are reported on the aliases column`() {
        val tooLong = "x".repeat(MAX_NAME_LENGTH + 1)
        val row = planImport(csv("Name,Relationship,Also known as\nJane Sample,Adverse party,ok; $tooLong\n"), emptyList()).single()

        assertEquals(listOf(FieldError("Also known as", "must be at most $MAX_NAME_LENGTH characters")), row.errors)
    }

    @Test
    fun `row and file descriptions leave out cell values`() {
        val file = csv("Name,Relationship\nJane Sample,Adverse party\n")
        val rendered = listOf(file.toString(), file.rows.single().toString(), planImport(file, emptyList()).single().toString())

        rendered.forEach { assertEquals(false, it.contains("Jane"), it) }
    }

    companion object {
        private const val MAX_ROWS = 100
    }
}
