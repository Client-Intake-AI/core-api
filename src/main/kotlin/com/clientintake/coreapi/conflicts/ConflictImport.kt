package com.clientintake.coreapi.conflicts

import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditActor
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.db.dbNowPlus
import com.clientintake.coreapi.db.jooq.enums.ConflictRelationship
import com.clientintake.coreapi.db.jooq.tables.records.ConflictRecordRecord
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_IMPORT
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_IMPORT_PREVIEW
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_RECORD
import com.clientintake.coreapi.db.jooq.tables.references.FIRM
import com.clientintake.coreapi.error.ApiException
import com.clientintake.coreapi.error.FieldError
import io.micronaut.context.annotation.Context
import io.micronaut.context.annotation.Factory
import io.micronaut.context.annotation.Value
import io.micronaut.context.exceptions.ConfigurationException
import io.micronaut.http.HttpStatus
import jakarta.inject.Singleton
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.security.MessageDigest
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

/** Import limits (`CONFLICT_IMPORT_*`). The file size limit is enforced by the server's multipart limit. */
data class ConflictImportSettings(
    val maxRows: Int,
    /** How long a preview can be committed. */
    val previewTtl: Duration,
)

@Factory
class ConflictImportSettingsFactory {
    /** Eager, so a bad configuration stops startup rather than the first import. */
    @Context
    fun conflictImportSettings(
        @Value("\${conflict-import.max-rows}") maxRows: Int,
        @Value("\${conflict-import.preview-ttl}") previewTtl: Duration,
    ): ConflictImportSettings {
        if (maxRows < 1) throw ConfigurationException("CONFLICT_IMPORT_MAX_ROWS must be at least 1")
        if (previewTtl <= Duration.ZERO) throw ConfigurationException("CONFLICT_IMPORT_PREVIEW_TTL must be more than 0")
        return ConflictImportSettings(maxRows, previewTtl)
    }
}

/** What an import does with a row. */
enum class ImportOutcome(
    val value: String,
) {
    ADD("add"),
    UPDATE("update"),
    UNCHANGED("unchanged"),
    ERROR("error"),
}

/** A row's outcome. [values] is what an add or update writes; [recordId] the matched entry (update, unchanged). */
internal class PlannedRow(
    val number: Int,
    val outcome: ImportOutcome,
    val name: String?,
    val values: ConflictRecordValues? = null,
    val recordId: UUID? = null,
    val changedFields: List<ConflictRecordField> = emptyList(),
    val errors: List<FieldError> = emptyList(),
) {
    override fun toString() = "PlannedRow(number=$number, outcome=$outcome)"
}

/** The upsert key: `conflict_record_active_key` without the firm. A missing file number is part of the key. */
private data class EntryKey(
    val normalizedName: String,
    val relationship: ConflictRelationship,
    val fileNumber: String?,
)

/**
 * Decides each row's outcome against the firm's [active] entries (LLD §8.5). Pure: the preview and the commit run it
 * on the same file and the same list, so the commit does exactly what the preview showed.
 *
 * A row matches the active entry with the same normalized name ([normalizeName]: case, accents, punctuation, legal
 * suffixes), relationship, and file number (as entered, trimmed), the database's upsert key. A match whose values
 * differ is an update, else unchanged; no match is an add. Deleted entries are never matched, changed, or removed.
 * Two rows with the same key: the later one is an error.
 */
internal fun planImport(
    file: ImportFile,
    active: List<ConflictRecordRecord>,
): List<PlannedRow> {
    val existing = active.associateBy { EntryKey(it.normalizedName!!, it.relationship!!, it.fileNumber) }
    val firstRowFor = mutableMapOf<EntryKey, Int>()
    return file.rows.map { row ->
        val name = row.cells[ImportColumn.NAME]
        val (body, choiceErrors) = row.toRecordBody(file.columns)
        val (values, errors) = validateRow(body, ConflictRecordValues(), choiceErrors)
        if (values == null) return@map PlannedRow(row.number, ImportOutcome.ERROR, name, errors = errors)

        val key = EntryKey(normalizeName(values.name!!), values.relationship!!, values.fileNumber)
        val first = firstRowFor.putIfAbsent(key, row.number)
        if (first != null) {
            val error = FieldError(ImportColumn.NAME.header, "repeats row $first (same name, relationship, and file number)")
            return@map PlannedRow(row.number, ImportOutcome.ERROR, name, errors = listOf(error))
        }

        val match = existing[key] ?: return@map PlannedRow(row.number, ImportOutcome.ADD, name, values)
        // Columns the file lacks keep the entry's values. Dates are re-checked against them (closed before opened).
        val before = match.toValues()
        val (merged, mergeErrors) = validateRow(body, before)
        if (merged == null) return@map PlannedRow(row.number, ImportOutcome.ERROR, name, recordId = match.id, errors = mergeErrors)
        val changed = merged.changedFrom(before)
        val outcome = if (changed.isEmpty()) ImportOutcome.UNCHANGED else ImportOutcome.UPDATE
        PlannedRow(row.number, outcome, name, merged, match.id, changed)
    }
}

/** An uploaded file: its name (stored on the import, never logged or returned) and content. */
class ImportUpload(
    val filename: String,
    val bytes: ByteArray,
) {
    override fun toString() = "ImportUpload(size=${bytes.size})"
}

private const val MAX_FILENAME_LENGTH = 255

/**
 * Conflict list import from a spreadsheet (PRI-24, F13, LLD §8.5): [preview], then [commit] with the preview's token.
 * Callers check the role ([CONFLICT_LIST_EDITOR_ROLES]) first.
 *
 * A preview writes nothing to the list. It records who previewed which file (by SHA-256) against which version of the
 * list (`firm.conflict_list_updated_at`), until when. The commit re-sends the file: it must be the same file, the
 * preview unexpired and not yet committed, and the list unchanged, so re-planning gives exactly the previewed outcome.
 */
@Singleton
class ConflictImport(
    private val dsl: DSLContext,
    private val auditLog: AuditLog,
    private val settings: ConflictImportSettings,
) {
    fun preview(
        user: CurrentUser,
        upload: ImportUpload,
    ): ConflictImportResponse {
        val file = parseImportFile(upload.filename, upload.bytes, settings.maxRows)
        return dsl.transactionResult { cfg ->
            val tx = DSL.using(cfg)
            // FOR SHARE: list writers update the firm row first, so the version and the entries read here agree.
            val version =
                tx
                    .select(FIRM.CONFLICT_LIST_UPDATED_AT)
                    .from(FIRM)
                    .where(FIRM.ID.eq(user.firmId))
                    .forShare()
                    .fetchSingle()
                    .value1()
            val rows = planImport(file, activeRecords(tx, user.firmId))
            val (token, expiresAt) =
                tx
                    .insertInto(CONFLICT_IMPORT_PREVIEW)
                    .set(CONFLICT_IMPORT_PREVIEW.FIRM_ID, user.firmId)
                    .set(CONFLICT_IMPORT_PREVIEW.UPLOADED_BY, user.id)
                    .set(CONFLICT_IMPORT_PREVIEW.FILE_SHA256, sha256(upload.bytes))
                    .set(CONFLICT_IMPORT_PREVIEW.LIST_VERSION, version)
                    .set(CONFLICT_IMPORT_PREVIEW.EXPIRES_AT, dbNowPlus(settings.previewTtl))
                    .returningResult(CONFLICT_IMPORT_PREVIEW.ID, CONFLICT_IMPORT_PREVIEW.EXPIRES_AT)
                    .fetchSingle()
            importResponse(token!!, rows, expiresAt = expiresAt)
        }
    }

    /**
     * Applies the previewed file in one transaction: adds and updates (each stamped with the import), skips unchanged
     * and error rows, records one `conflict_import` row and one `conflict_import_committed` event, and moves the list's
     * `conflict_list_updated_at` when an entry changed. Never deletes an entry.
     *
     * 404/403 for another firm's preview, 403 for another user's; 409 `PREVIEW_USED`, `PREVIEW_EXPIRED`, or
     * `LIST_CHANGED` (preview again); 422 if the file isn't the previewed one.
     */
    fun commit(
        user: CurrentUser,
        upload: ImportUpload,
        previewToken: UUID,
    ): ConflictImportResponse {
        val file = parseImportFile(upload.filename, upload.bytes, settings.maxRows)
        return dsl.transactionResult { cfg ->
            val tx = DSL.using(cfg)
            // FOR UPDATE: a second commit of the same preview waits, then sees it used.
            val preview =
                tx
                    .selectFrom(CONFLICT_IMPORT_PREVIEW)
                    .where(CONFLICT_IMPORT_PREVIEW.ID.eq(previewToken))
                    .forUpdate()
                    .fetchOne()
            user.requireSameFirm(preview?.firmId)
            if (preview!!.uploadedBy != user.id) {
                throw ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only the user who made the preview can commit it")
            }
            if (preview.importId != null) {
                throw ApiException(HttpStatus.CONFLICT, "PREVIEW_USED", "This preview was already committed. Preview the file again.")
            }
            val expired =
                tx.fetchExists(
                    CONFLICT_IMPORT_PREVIEW,
                    CONFLICT_IMPORT_PREVIEW.ID.eq(previewToken),
                    CONFLICT_IMPORT_PREVIEW.EXPIRES_AT.le(DSL.currentOffsetDateTime()),
                )
            if (expired) throw ApiException(HttpStatus.CONFLICT, "PREVIEW_EXPIRED", "This preview has expired. Preview the file again.")
            if (!MessageDigest.isEqual(preview.fileSha256, sha256(upload.bytes))) {
                throw ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "VALIDATION_FAILED",
                    "Request validation failed",
                    listOf(FieldError("file", "must be the file that was previewed")),
                )
            }
            // Locks the firm row until commit, like every other list change (touchConflictList).
            val version =
                tx
                    .select(FIRM.CONFLICT_LIST_UPDATED_AT)
                    .from(FIRM)
                    .where(FIRM.ID.eq(user.firmId))
                    .forUpdate()
                    .fetchSingle()
                    .value1()
            if (version?.toInstant() != preview.listVersion?.toInstant()) {
                throw ApiException(
                    HttpStatus.CONFLICT,
                    "LIST_CHANGED",
                    "The conflict list changed after the preview. Preview the file again.",
                )
            }

            val rows = planImport(file, activeRecords(tx, user.firmId))
            val summary = summarize(rows)
            val (added, updated, failed) = Triple(summary.add, summary.update, summary.error)
            val importId =
                tx
                    .insertInto(CONFLICT_IMPORT)
                    .set(CONFLICT_IMPORT.FIRM_ID, user.firmId)
                    .set(CONFLICT_IMPORT.UPLOADED_BY, user.id)
                    .set(CONFLICT_IMPORT.FILENAME, upload.filename.trim().take(MAX_FILENAME_LENGTH))
                    .set(CONFLICT_IMPORT.ROWS_ADDED, added)
                    .set(CONFLICT_IMPORT.ROWS_UPDATED, updated)
                    .set(CONFLICT_IMPORT.ROWS_FAILED, failed)
                    .returningResult(CONFLICT_IMPORT.ID)
                    .fetchSingle()
                    .value1()!!
            if (added + updated > 0) touchConflictList(tx, user.firmId)
            val applied = rows.map { apply(tx, user, importId, it) }
            tx
                .update(CONFLICT_IMPORT_PREVIEW)
                .set(CONFLICT_IMPORT_PREVIEW.IMPORT_ID, importId)
                .where(CONFLICT_IMPORT_PREVIEW.ID.eq(previewToken))
                .execute()
            auditLog.record(
                tx,
                AuditActor(user.firmId, user.id),
                AuditAction.CONFLICT_IMPORT_COMMITTED,
                AuditEntity.CONFLICT_IMPORT,
                importId,
                mapOf("rowsAdded" to added, "rowsUpdated" to updated, "rowsFailed" to failed),
            )
            importResponse(previewToken, applied, importId = importId)
        }
    }

    /** Writes an add or update; returns the row with the entry's ID. Other rows write nothing. */
    private fun apply(
        tx: DSLContext,
        user: CurrentUser,
        importId: UUID,
        row: PlannedRow,
    ): PlannedRow =
        when (row.outcome) {
            ImportOutcome.ADD -> {
                val id =
                    tx
                        .insertInto(CONFLICT_RECORD)
                        .set(row.values!!.columns())
                        .set(CONFLICT_RECORD.FIRM_ID, user.firmId)
                        .set(CONFLICT_RECORD.CREATED_BY, user.id)
                        .set(CONFLICT_RECORD.IMPORT_ID, importId)
                        .returningResult(CONFLICT_RECORD.ID)
                        .fetchSingle()
                        .value1()
                PlannedRow(row.number, row.outcome, row.name, row.values, id, row.changedFields)
            }
            ImportOutcome.UPDATE -> {
                tx
                    .update(CONFLICT_RECORD)
                    .set(row.values!!.columns())
                    .set(CONFLICT_RECORD.UPDATED_BY, user.id)
                    .set(CONFLICT_RECORD.UPDATED_AT, DSL.currentOffsetDateTime())
                    .set(CONFLICT_RECORD.IMPORT_ID, importId)
                    .where(CONFLICT_RECORD.ID.eq(row.recordId))
                    .execute()
                row
            }
            ImportOutcome.UNCHANGED, ImportOutcome.ERROR -> row
        }

    private fun activeRecords(
        tx: DSLContext,
        firmId: UUID,
    ): List<ConflictRecordRecord> =
        tx
            .selectFrom(CONFLICT_RECORD)
            .where(CONFLICT_RECORD.FIRM_ID.eq(firmId), CONFLICT_RECORD.DELETED_AT.isNull)
            .fetch()
}

private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

private fun summarize(rows: List<PlannedRow>): ConflictImportSummary {
    val count = rows.groupingBy { it.outcome }.eachCount()
    return ConflictImportSummary(
        add = count[ImportOutcome.ADD] ?: 0,
        update = count[ImportOutcome.UPDATE] ?: 0,
        unchanged = count[ImportOutcome.UNCHANGED] ?: 0,
        error = count[ImportOutcome.ERROR] ?: 0,
    )
}

private fun importResponse(
    previewToken: UUID,
    rows: List<PlannedRow>,
    expiresAt: OffsetDateTime? = null,
    importId: UUID? = null,
) = ConflictImportResponse(previewToken, expiresAt, importId, summarize(rows), rows.map { it.toView() })

private fun PlannedRow.toView() =
    ConflictImportRowView(
        row = number,
        outcome = outcome.value,
        name = name,
        recordId = recordId,
        changedFields = changedFields.map { it.json }.takeIf { outcome == ImportOutcome.UPDATE },
        errors = errors.takeIf { outcome == ImportOutcome.ERROR },
    )
