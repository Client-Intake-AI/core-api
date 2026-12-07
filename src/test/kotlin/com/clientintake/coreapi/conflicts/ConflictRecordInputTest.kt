package com.clientintake.coreapi.conflicts

import com.clientintake.coreapi.db.jooq.enums.ConflictEntityType
import com.clientintake.coreapi.db.jooq.enums.ConflictMatterStatus
import com.clientintake.coreapi.db.jooq.enums.ConflictRelationship
import com.clientintake.coreapi.error.ApiException
import com.clientintake.coreapi.error.FieldError
import io.micronaut.http.HttpStatus
import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.LocalDate

class ConflictRecordInputTest {
    private val json = JsonMapper.createDefault()

    private fun node(body: String): JsonNode = json.readValue(body, JsonNode::class.java)!!

    private fun apply(
        body: String,
        base: ConflictRecordValues = ConflictRecordValues(),
    ) = applyConflictRecordBody(node(body), base)

    private fun errors(
        body: String,
        base: ConflictRecordValues = ConflictRecordValues(),
    ): List<FieldError> {
        val e = assertThrows<ApiException> { apply(body, base) }
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, e.status)
        assertEquals("VALIDATION_FAILED", e.code)
        return e.fields!!
    }

    private val existing =
        ConflictRecordValues(
            name = "Northgate Property Management Inc.",
            entityType = ConflictEntityType.ORGANIZATION,
            relationship = ConflictRelationship.ADVERSE_PARTY,
            fileNumber = "F-100",
            matterStatus = ConflictMatterStatus.OPEN,
            dateOpened = LocalDate.of(2024, 1, 15),
            aliases = listOf("Northgate PM"),
            notes = "Landlord",
        )

    @Test
    fun `a full body is parsed, trimmed, and typed`() {
        val values =
            apply(
                """
                {"name":"  Jane Doe ","entityType":"individual","relationship":"former_client","fileNumber":" F-1 ",
                 "matterStatus":"closed","dateOpened":"2023-02-01","dateClosed":"2023-02-01","responsibleLawyer":"A. Lawyer",
                 "aliases":[" Janie ","J. Doe"],"notes":"n"}
                """,
            )

        assertEquals(
            ConflictRecordValues(
                name = "Jane Doe",
                entityType = ConflictEntityType.INDIVIDUAL,
                relationship = ConflictRelationship.FORMER_CLIENT,
                fileNumber = "F-1",
                matterStatus = ConflictMatterStatus.CLOSED,
                dateOpened = LocalDate.of(2023, 2, 1),
                dateClosed = LocalDate.of(2023, 2, 1),
                responsibleLawyer = "A. Lawyer",
                aliases = listOf("Janie", "J. Doe"),
                notes = "n",
            ),
            values,
        )
    }

    @Test
    fun `name and relationship are required on create`() {
        assertEquals(
            listOf(FieldError("name", "is required"), FieldError("relationship", "is required")),
            errors("{}"),
        )
    }

    @Test
    fun `blank text counts as absent`() {
        val values = apply("""{"name":"Jane","relationship":"adverse_party","fileNumber":"  ","notes":""}""")
        assertEquals(null, values.fileNumber)
        assertEquals(null, values.notes)
        assertEquals(listOf(FieldError("name", "is required")), errors("""{"name":"   ","relationship":"adverse_party"}"""))
    }

    @Test
    fun `invalid values get one error per field, sorted, without echoing the value`() {
        val errors =
            errors(
                """
                {"name":42,"entityType":"Person-Secret","relationship":"client","matterStatus":"pending",
                 "dateOpened":"15/01/2024","dateClosed":"2024-02-30","aliases":"Secret Alias","notes":["x"],"extra":"Secret"}
                """,
            )

        assertEquals(
            listOf(
                FieldError("aliases", "must be a list of names"),
                FieldError("dateClosed", "must be a date in YYYY-MM-DD format"),
                FieldError("dateOpened", "must be a date in YYYY-MM-DD format"),
                FieldError("entityType", "must be one of individual, organization"),
                FieldError("extra", "is not a known field"),
                FieldError("matterStatus", "must be one of open, closed"),
                FieldError("name", "must be text"),
                FieldError("notes", "must be text"),
                FieldError("relationship", "must be one of current_client, former_client, adverse_party, related_party"),
            ),
            errors,
        )
        assertFalse(errors.any { it.message.contains("Secret") }, errors.toString())
    }

    @ParameterizedTest
    @ValueSource(strings = ["2024-1-05", "20240105", "2024-01-05T00:00", "+2024-01-05", "2024-13-01"])
    fun `dates must be YYYY-MM-DD`(date: String) {
        assertEquals(
            listOf(FieldError("dateOpened", "must be a date in YYYY-MM-DD format")),
            errors("""{"name":"Jane","relationship":"adverse_party","dateOpened":"$date"}"""),
        )
    }

    @Test
    fun `the closed date can't be before the opened date`() {
        assertEquals(
            listOf(FieldError("dateClosed", "must not be before dateOpened")),
            errors("""{"name":"Jane","relationship":"adverse_party","dateOpened":"2024-03-02","dateClosed":"2024-03-01"}"""),
        )
    }

    @Test
    fun `the date order is checked against the stored date on a partial edit`() {
        assertEquals(
            listOf(FieldError("dateClosed", "must not be before dateOpened")),
            errors("""{"dateClosed":"2023-12-31"}""", existing),
        )
    }

    @Test
    fun `alias errors are reported per item`() {
        assertEquals(
            listOf(FieldError("aliases[1]", "must be non-empty text"), FieldError("aliases[2]", "must be non-empty text")),
            errors("""{"name":"Jane","relationship":"adverse_party","aliases":["ok"," ",7]}"""),
        )
    }

    @Test
    fun `too many aliases or too long text is refused`() {
        val aliases = (0..MAX_ALIASES).joinToString(",") { "\"a$it\"" }
        val longName = "x".repeat(MAX_NAME_LENGTH + 1)
        assertEquals(
            listOf(
                FieldError("aliases", "must have at most $MAX_ALIASES names"),
                FieldError("name", "must be at most $MAX_NAME_LENGTH characters"),
            ),
            errors("""{"name":"$longName","relationship":"adverse_party","aliases":[$aliases]}"""),
        )
    }

    @Test
    fun `a name with nothing left to match on is refused`() {
        assertEquals(
            listOf(FieldError("name", "must contain a name, not only punctuation or legal suffixes")),
            errors("""{"name":"Inc. ---","relationship":"adverse_party"}"""),
        )
    }

    @Test
    fun `a body that isn't an object is 400`() {
        val e = assertThrows<ApiException> { apply("""["name"]""") }
        assertEquals(HttpStatus.BAD_REQUEST, e.status)
    }

    @Test
    fun `a partial edit keeps absent fields and clears null ones`() {
        val values = apply("""{"fileNumber":"F-200","notes":null,"aliases":null}""", existing)

        assertEquals(existing.copy(fileNumber = "F-200", notes = null, aliases = emptyList()), values)
    }

    @Test
    fun `required fields can't be cleared on a partial edit`() {
        assertEquals(
            listOf(FieldError("name", "is required"), FieldError("relationship", "is required")),
            errors("""{"name":null,"relationship":null}""", existing),
        )
    }

    @Test
    fun `changed fields are the ones whose value differs, by JSON name`() {
        val after = apply("""{"fileNumber":"F-200","notes":"Landlord","aliases":["Northgate PM","NPM"]}""", existing)

        assertEquals(listOf(ConflictRecordField.FILE_NUMBER, ConflictRecordField.ALIASES), after.changedFrom(existing))
        assertEquals(listOf("fileNumber", "aliases"), after.changedFrom(existing).map { it.auditName })
        assertEquals(emptyList<ConflictRecordField>(), apply("{}", existing).changedFrom(existing))
    }

    @Test
    fun `toString leaves out client data`() {
        assertFalse(existing.toString().contains("Northgate"), existing.toString())
    }
}
