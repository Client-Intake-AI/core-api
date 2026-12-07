package com.clientintake.coreapi.conflicts

import com.clientintake.coreapi.audit.AuditName
import com.clientintake.coreapi.db.jooq.enums.ConflictEntityType
import com.clientintake.coreapi.db.jooq.enums.ConflictMatterStatus
import com.clientintake.coreapi.db.jooq.enums.ConflictRelationship
import com.clientintake.coreapi.error.ApiException
import com.clientintake.coreapi.error.FieldError
import io.micronaut.http.HttpStatus
import io.micronaut.json.tree.JsonNode
import org.jooq.EnumType
import java.time.LocalDate
import java.time.format.DateTimeParseException

const val MAX_NAME_LENGTH = 300
const val MAX_ALIASES = 50
private const val MAX_FILE_NUMBER_LENGTH = 100
private const val MAX_LAWYER_LENGTH = 200
private const val MAX_NOTES_LENGTH = 4000
private val DATE = Regex("""^\d{4}-\d{2}-\d{2}$""")

/** A conflict list entry's editable fields (LLD §8.5). [name] and [relationship] are null only while being built. */
data class ConflictRecordValues(
    val name: String? = null,
    val entityType: ConflictEntityType? = null,
    val relationship: ConflictRelationship? = null,
    val fileNumber: String? = null,
    val matterStatus: ConflictMatterStatus? = null,
    val dateOpened: LocalDate? = null,
    val dateClosed: LocalDate? = null,
    val responsibleLawyer: String? = null,
    val aliases: List<String> = emptyList(),
    val notes: String? = null,
) {
    /** The fields whose value differs from [before]: for a new entry, pass the empty [ConflictRecordValues]. */
    fun changedFrom(before: ConflictRecordValues): List<ConflictRecordField> =
        ConflictRecordField.entries.filter { it.of(this) != it.of(before) }

    // Never print client data, even by accident (CLAUDE.md rule 1).
    override fun toString() = "ConflictRecordValues(relationship=$relationship)"
}

/** The request body's fields, by JSON name. Also the names an audit event lists under `changedFields`. */
enum class ConflictRecordField(
    val json: String,
    val of: (ConflictRecordValues) -> Any?,
) : AuditName {
    NAME("name", ConflictRecordValues::name),
    ENTITY_TYPE("entityType", ConflictRecordValues::entityType),
    RELATIONSHIP("relationship", ConflictRecordValues::relationship),
    FILE_NUMBER("fileNumber", ConflictRecordValues::fileNumber),
    MATTER_STATUS("matterStatus", ConflictRecordValues::matterStatus),
    DATE_OPENED("dateOpened", ConflictRecordValues::dateOpened),
    DATE_CLOSED("dateClosed", ConflictRecordValues::dateClosed),
    RESPONSIBLE_LAWYER("responsibleLawyer", ConflictRecordValues::responsibleLawyer),
    ALIASES("aliases", ConflictRecordValues::aliases),
    NOTES("notes", ConflictRecordValues::notes),
    ;

    override val auditName: String get() = json
}

/**
 * Applies a POST or PATCH body to [base] and returns the result. Fields absent from [body] keep their [base] value;
 * `null` clears an optional field. Text is trimmed and blank text counts as absent.
 *
 * Every problem is reported in one 422 `VALIDATION_FAILED` with an error per field; messages never echo values.
 * A body that isn't a JSON object is 400.
 */
fun applyConflictRecordBody(
    body: JsonNode,
    base: ConflictRecordValues = ConflictRecordValues(),
): ConflictRecordValues {
    if (!body.isObject) throw ApiException(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "The body must be a JSON object")
    val reader = BodyReader(body)
    val known = ConflictRecordField.entries.map { it.json }.toSet()
    body
        .entries()
        .map { it.key }
        .filter { it !in known }
        .sorted()
        .forEach { reader.errors += FieldError(it, "is not a known field") }

    val values =
        with(reader) {
            ConflictRecordValues(
                name =
                    read(ConflictRecordField.NAME, base.name) {
                        text(it, MAX_NAME_LENGTH)?.also { name ->
                            // The matcher skips names that normalize to "", so such an entry could never match.
                            if (normalizeName(name).isEmpty()) invalid("must contain a name, not only punctuation or legal suffixes")
                        }
                    },
                entityType = read(ConflictRecordField.ENTITY_TYPE, base.entityType) { enum(it, ConflictEntityType.entries) },
                relationship = read(ConflictRecordField.RELATIONSHIP, base.relationship) { enum(it, ConflictRelationship.entries) },
                fileNumber = read(ConflictRecordField.FILE_NUMBER, base.fileNumber) { text(it, MAX_FILE_NUMBER_LENGTH) },
                matterStatus = read(ConflictRecordField.MATTER_STATUS, base.matterStatus) { enum(it, ConflictMatterStatus.entries) },
                dateOpened = read(ConflictRecordField.DATE_OPENED, base.dateOpened) { date(it) },
                dateClosed = read(ConflictRecordField.DATE_CLOSED, base.dateClosed) { date(it) },
                responsibleLawyer = read(ConflictRecordField.RESPONSIBLE_LAWYER, base.responsibleLawyer) { text(it, MAX_LAWYER_LENGTH) },
                aliases = read(ConflictRecordField.ALIASES, base.aliases) { aliases(it) },
                notes = read(ConflictRecordField.NOTES, base.notes) { text(it, MAX_NOTES_LENGTH) },
            )
        }

    with(reader) {
        // Checks on the combined result, skipped for fields that already have an error.
        if (values.name == null) error(ConflictRecordField.NAME, "is required")
        if (values.relationship == null) error(ConflictRecordField.RELATIONSHIP, "is required")
        if (values.dateOpened != null && values.dateClosed != null && values.dateClosed < values.dateOpened) {
            error(ConflictRecordField.DATE_CLOSED, "must not be before dateOpened")
        }
    }
    if (reader.errors.isNotEmpty()) {
        throw ApiException(
            HttpStatus.UNPROCESSABLE_ENTITY,
            "VALIDATION_FAILED",
            "Request validation failed",
            reader.errors.sortedBy { it.field },
        )
    }
    return values
}

/** A field's value is invalid. A null [message] means the errors were already recorded (per alias). */
private class InvalidField(
    override val message: String?,
) : RuntimeException(message, null, false, false)

private fun invalid(message: String): Nothing = throw InvalidField(message)

private class BodyReader(
    private val body: JsonNode,
) {
    val errors = mutableListOf<FieldError>()

    /** The parsed value of [field] if present in the body, else [current]. On an error, records it and keeps [current]. */
    fun <T> read(
        field: ConflictRecordField,
        current: T,
        parse: (JsonNode) -> T,
    ): T {
        val node = body.get(field.json) ?: return current
        return try {
            parse(node)
        } catch (e: InvalidField) {
            e.message?.let { errors += FieldError(field.json, it) }
            current
        }
    }

    fun error(
        field: ConflictRecordField,
        message: String,
    ) {
        if (errors.none { it.field == field.json || it.field.startsWith("${field.json}[") }) errors += FieldError(field.json, message)
    }

    fun text(
        node: JsonNode,
        max: Int,
    ): String? {
        if (node.isNull) return null
        if (!node.isString) invalid("must be text")
        val value = node.stringValue.trim()
        if (value.length > max) invalid("must be at most $max characters")
        return value.ifEmpty { null }
    }

    fun <E : EnumType> enum(
        node: JsonNode,
        values: List<E>,
    ): E? {
        if (node.isNull) return null
        return values.firstOrNull { node.isString && it.literal == node.stringValue }
            ?: invalid("must be one of ${values.joinToString { it.literal }}")
    }

    fun date(node: JsonNode): LocalDate? {
        if (node.isNull) return null
        val message = "must be a date in YYYY-MM-DD format"
        if (!node.isString || !DATE.matches(node.stringValue)) invalid(message)
        return try {
            LocalDate.parse(node.stringValue)
        } catch (_: DateTimeParseException) {
            invalid(message)
        }
    }

    // Item errors are reported per index (aliases[2]); any of them leaves the aliases unchanged.
    fun aliases(node: JsonNode): List<String> {
        if (node.isNull) return emptyList()
        if (!node.isArray) invalid("must be a list of names")
        if (node.size() > MAX_ALIASES) invalid("must have at most $MAX_ALIASES names")
        val itemErrors = mutableListOf<FieldError>()
        val aliases =
            node.values().mapIndexedNotNull { i, item ->
                val alias = if (item.isString) item.stringValue.trim() else ""
                when {
                    alias.isEmpty() -> null.also { itemErrors += FieldError("aliases[$i]", "must be non-empty text") }
                    alias.length > MAX_NAME_LENGTH ->
                        null.also {
                            itemErrors +=
                                FieldError("aliases[$i]", "must be at most $MAX_NAME_LENGTH characters")
                        }
                    else -> alias
                }
            }
        if (itemErrors.isNotEmpty()) {
            errors += itemErrors
            throw InvalidField(null)
        }
        return aliases
    }
}
