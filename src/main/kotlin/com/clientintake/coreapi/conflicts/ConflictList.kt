package com.clientintake.coreapi.conflicts

import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditActor
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.db.jooq.enums.ConflictMatterStatus
import com.clientintake.coreapi.db.jooq.enums.ConflictRelationship
import com.clientintake.coreapi.db.jooq.enums.UserRole
import com.clientintake.coreapi.db.jooq.tables.records.ConflictRecordRecord
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_RECORD
import com.clientintake.coreapi.db.jooq.tables.references.FIRM
import com.clientintake.coreapi.error.ApiException
import com.clientintake.coreapi.error.FieldError
import com.clientintake.coreapi.submission.DEFAULT_PAGE_SIZE
import com.clientintake.coreapi.submission.MAX_PAGE_SIZE
import io.micronaut.http.HttpStatus
import io.micronaut.json.tree.JsonNode
import jakarta.inject.Singleton
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.EnumType
import org.jooq.Field
import org.jooq.ResultQuery
import org.jooq.exception.DataAccessException
import org.jooq.impl.DSL
import java.time.OffsetDateTime
import java.util.Base64
import java.util.UUID

/**
 * Who may add, edit, and delete conflict list entries. Open decision (LLD §13, PRI-19): all firm users for now.
 * Narrow this set once the firm decides.
 */
val CONFLICT_LIST_EDITOR_ROLES: Set<UserRole> = UserRole.entries.toSet()

private const val MAX_SEARCH_LENGTH = 200
private const val UNIQUE_VIOLATION = "23505"

/** Validated `GET /conflicts` parameters. Build with [parse], which reports every bad value in one 422. */
data class ConflictListQuery(
    /** Matches part of the name or of an alias, ignoring case (and accents and legal suffixes for the name). */
    val search: String? = null,
    val relationship: ConflictRelationship? = null,
    val matterStatus: ConflictMatterStatus? = null,
    val includeDeleted: Boolean = false,
    val limit: Int = DEFAULT_PAGE_SIZE,
    /** The last entry of the previous page. */
    val after: UUID? = null,
) {
    // The search term is client data.
    override fun toString() = "ConflictListQuery(relationship=$relationship, matterStatus=$matterStatus, includeDeleted=$includeDeleted)"

    companion object {
        fun parse(
            q: String?,
            relationship: String?,
            matterStatus: String?,
            includeDeleted: String?,
            limit: String?,
            cursor: String?,
        ): ConflictListQuery {
            val errors = mutableListOf<FieldError>()

            fun <T> param(
                name: String,
                raw: String?,
                message: String,
                parse: (String) -> T?,
            ): T? = if (raw == null) null else parse(raw) ?: null.also { errors += FieldError(name, message) }

            fun <E : EnumType> enum(
                name: String,
                raw: String?,
                values: List<E>,
            ): E? = param(name, raw, "must be one of ${values.joinToString { it.literal }}") { v -> values.firstOrNull { it.literal == v } }

            val query =
                ConflictListQuery(
                    search =
                        param("q", q, "must be at most $MAX_SEARCH_LENGTH characters") {
                            it.trim().takeIf { t -> t.length <= MAX_SEARCH_LENGTH }
                        }?.ifEmpty { null },
                    relationship = enum("relationship", relationship, ConflictRelationship.entries),
                    matterStatus = enum("matterStatus", matterStatus, ConflictMatterStatus.entries),
                    includeDeleted =
                        param("includeDeleted", includeDeleted, "must be true or false") { it.toBooleanStrictOrNull() } ?: false,
                    limit =
                        param("limit", limit, "must be a whole number from 1 to $MAX_PAGE_SIZE") {
                            it.toIntOrNull()?.takeIf { n -> n in 1..MAX_PAGE_SIZE }
                        } ?: DEFAULT_PAGE_SIZE,
                    after = param("cursor", cursor, "must be a nextCursor returned by this endpoint") { decodeCursor(it) },
                )
            if (errors.isNotEmpty()) {
                throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "Request validation failed", errors)
            }
            return query
        }
    }
}

/**
 * The cursor holds only the last entry's ID: the sort key (the name) is client data, which must not travel in URLs.
 * The next page's position is read from that entry, within the firm.
 */
internal fun encodeCursor(id: UUID): String = Base64.getUrlEncoder().withoutPadding().encodeToString(id.toString().toByteArray())

internal fun decodeCursor(value: String): UUID? =
    try {
        UUID.fromString(String(Base64.getUrlDecoder().decode(value)))
    } catch (_: IllegalArgumentException) {
        null
    }

/**
 * The firm's conflict list (PRI-19, LLD F10, §8.5). Every query is scoped to the signed-in user's firm.
 *
 * Each add, edit, and delete runs in one transaction that also moves the firm's `conflict_list_updated_at` (which
 * marks earlier checks as "re-check needed", F11) and writes one audit event with the changed field names. Changes
 * never re-run conflict checks.
 */
@Singleton
class ConflictList(
    private val dsl: DSLContext,
    private val auditLog: AuditLog,
) {
    /** One page of entries, by name (case-insensitive), then ID. Deleted entries only with `includeDeleted`. */
    fun list(
        user: CurrentUser,
        query: ConflictListQuery,
    ): ConflictRecordPage {
        val rows = listQuery(dsl, user.firmId, query).fetch()
        val items = rows.take(query.limit).map { it.toView() }
        // One extra row was fetched to learn whether another page exists.
        val next = if (rows.size > query.limit) encodeCursor(items.last().id) else null
        return ConflictRecordPage(items, next)
    }

    fun create(
        user: CurrentUser,
        body: JsonNode,
    ): ConflictRecordView {
        user.requireAnyRole(CONFLICT_LIST_EDITOR_ROLES)
        val values = applyConflictRecordBody(body)
        return rejectingDuplicates {
            dsl.transactionResult { cfg ->
                val tx = DSL.using(cfg)
                touchConflictList(tx, user.firmId)
                val row =
                    tx
                        .insertInto(CONFLICT_RECORD)
                        .set(values.columns())
                        .set(CONFLICT_RECORD.FIRM_ID, user.firmId)
                        .set(CONFLICT_RECORD.CREATED_BY, user.id)
                        .returning()
                        .fetchSingle()
                audit(tx, user, AuditAction.CONFLICT_RECORD_CREATED, row.id!!, values.changedFrom(ConflictRecordValues()))
                row.toView()
            }
        }
    }

    /** Applies a partial update. A PATCH that changes nothing writes nothing. A deleted entry can't be edited (409). */
    fun update(
        user: CurrentUser,
        id: UUID,
        body: JsonNode,
    ): ConflictRecordView {
        user.requireAnyRole(CONFLICT_LIST_EDITOR_ROLES)
        return rejectingDuplicates {
            dsl.transactionResult { cfg ->
                val tx = DSL.using(cfg)
                val row = lockFirmOwned(tx, id, user)
                if (row.deletedAt != null) {
                    throw ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "A deleted conflict entry can't be edited")
                }
                val before = row.toValues()
                val after = applyConflictRecordBody(body, before)
                val changed = after.changedFrom(before)
                if (changed.isEmpty()) return@transactionResult row.toView()
                touchConflictList(tx, user.firmId)
                val updated =
                    tx
                        .update(CONFLICT_RECORD)
                        .set(after.columns())
                        .set(CONFLICT_RECORD.UPDATED_BY, user.id)
                        .set(CONFLICT_RECORD.UPDATED_AT, DSL.currentOffsetDateTime())
                        .where(CONFLICT_RECORD.ID.eq(id))
                        .returning()
                        .fetchSingle()
                audit(tx, user, AuditAction.CONFLICT_RECORD_UPDATED, id, changed)
                updated.toView()
            }
        }
    }

    /** Soft delete: sets `deleted_at`, so the entry is kept but no longer matched. Deleting it again changes nothing. */
    fun delete(
        user: CurrentUser,
        id: UUID,
    ) {
        user.requireAnyRole(CONFLICT_LIST_EDITOR_ROLES)
        dsl.transaction { cfg ->
            val tx = DSL.using(cfg)
            val row = lockFirmOwned(tx, id, user)
            if (row.deletedAt != null) return@transaction
            touchConflictList(tx, user.firmId)
            tx
                .update(CONFLICT_RECORD)
                .set(CONFLICT_RECORD.DELETED_AT, DSL.currentOffsetDateTime())
                .where(CONFLICT_RECORD.ID.eq(id))
                .execute()
            audit(tx, user, AuditAction.CONFLICT_RECORD_DELETED, id, emptyList())
        }
    }

    /**
     * The firm's active entries, as the matcher takes them (for the check job, PRI-25). Deleted entries are never
     * matched (CLAUDE.md rule 7). Pass the transaction's [DSLContext] when reading as part of a larger write.
     */
    fun activeCandidates(
        tx: DSLContext,
        firmId: UUID,
    ): List<ConflictCandidate> =
        tx
            .select(CONFLICT_RECORD.ID, CONFLICT_RECORD.NAME, CONFLICT_RECORD.ALIASES)
            .from(CONFLICT_RECORD)
            .where(CONFLICT_RECORD.FIRM_ID.eq(firmId), CONFLICT_RECORD.DELETED_AT.isNull)
            .fetch { (id, name, aliases) -> ConflictCandidate(id!!, name!!, aliases.orEmpty().filterNotNull()) }

    // FOR UPDATE: two concurrent edits of one entry apply one after the other, each with its own audit event.
    private fun lockFirmOwned(
        tx: DSLContext,
        id: UUID,
        user: CurrentUser,
    ): ConflictRecordRecord {
        val row =
            tx
                .selectFrom(CONFLICT_RECORD)
                .where(CONFLICT_RECORD.ID.eq(id))
                .forUpdate()
                .fetchOne()
        user.requireSameFirm(row?.firmId)
        return row!!
    }

    /** One event per change, with the changed fields' names (never their values). */
    private fun audit(
        tx: DSLContext,
        user: CurrentUser,
        action: AuditAction,
        id: UUID,
        changed: List<ConflictRecordField>,
    ) {
        val metadata = if (changed.isEmpty()) emptyMap() else mapOf("changedFields" to changed)
        auditLog.record(tx, AuditActor(user.firmId, user.id), action, AuditEntity.CONFLICT_RECORD, id, metadata)
    }

    // conflict_record_active_key: one active entry per (firm, normalized name, relationship, file number).
    // The primary key is the table's only other unique constraint, and IDs are generated.
    private fun <T> rejectingDuplicates(block: () -> T): T =
        try {
            block()
        } catch (e: DataAccessException) {
            if (e.sqlState() != UNIQUE_VIOLATION) throw e
            throw ApiException(
                HttpStatus.CONFLICT,
                "DUPLICATE_ENTRY",
                "An active conflict entry with the same name, relationship, and file number already exists",
            )
        }
}

/**
 * Moves the firm's `conflict_list_updated_at` (F11 "re-check needed"). Called before the entry is written, so the
 * firm row stays locked until commit: a conflict check that locks it `FOR SHARE` before reading the list (PRI-25)
 * either sees this change or ran before this timestamp. `clock_timestamp()` is read after any wait for that lock.
 * Also used by the import (PRI-24).
 */
internal fun touchConflictList(
    tx: DSLContext,
    firmId: UUID,
) {
    tx
        .update(FIRM)
        .set(FIRM.CONFLICT_LIST_UPDATED_AT, DSL.field("clock_timestamp()", OffsetDateTime::class.java))
        .where(FIRM.ID.eq(firmId))
        .execute()
}

/**
 * The list query, by `lower(name), id`. Fetches `limit + 1` rows. The cursor entry's position is read within the
 * firm, so another firm's ID yields an empty page. Internal so tests can check it directly.
 */
internal fun listQuery(
    dsl: DSLContext,
    firmId: UUID,
    query: ConflictListQuery,
): ResultQuery<ConflictRecordRecord> {
    val sortName = DSL.lower(CONFLICT_RECORD.NAME)
    val conditions =
        listOfNotNull<Condition>(
            CONFLICT_RECORD.FIRM_ID.eq(firmId),
            if (query.includeDeleted) null else CONFLICT_RECORD.DELETED_AT.isNull,
            query.relationship?.let { CONFLICT_RECORD.RELATIONSHIP.eq(it) },
            query.matterStatus?.let { CONFLICT_RECORD.MATTER_STATUS.eq(it) },
            query.search?.let { searchCondition(it) },
            query.after?.let { after ->
                val c = CONFLICT_RECORD.`as`("cursor_entry")
                DSL.row(sortName, CONFLICT_RECORD.ID).gt(
                    DSL.select(DSL.lower(c.NAME), c.ID).from(c).where(c.ID.eq(after), c.FIRM_ID.eq(firmId)),
                )
            },
        )
    return dsl
        .selectFrom(CONFLICT_RECORD)
        .where(conditions)
        .orderBy(sortName, CONFLICT_RECORD.ID)
        .limit(query.limit + 1)
}

// contains*/containsIgnoreCase escape LIKE wildcards, so `%` or `_` in the term match literally.
private fun searchCondition(term: String): Condition {
    val alias = DSL.field(DSL.name("a", "alias"), String::class.java)
    val inAliases =
        DSL.exists(
            DSL.selectOne().from(DSL.unnest(CONFLICT_RECORD.ALIASES).`as`("a", "alias")).where(alias.containsIgnoreCase(term)),
        )
    val normalized = normalizeName(term)
    return DSL.or(
        listOfNotNull(
            CONFLICT_RECORD.NAME.containsIgnoreCase(term),
            normalized.takeIf { it.isNotEmpty() }?.let { CONFLICT_RECORD.NORMALIZED_NAME.contains(it) },
            inAliases,
        ),
    )
}

/** Column values for [values], with the normalized name the matcher compares (and the duplicate key uses). */
internal fun ConflictRecordValues.columns(): Map<Field<*>, Any?> =
    mapOf(
        CONFLICT_RECORD.NAME to name!!,
        CONFLICT_RECORD.NORMALIZED_NAME to normalizeName(name),
        CONFLICT_RECORD.ENTITY_TYPE to entityType,
        CONFLICT_RECORD.RELATIONSHIP to relationship!!,
        CONFLICT_RECORD.FILE_NUMBER to fileNumber,
        CONFLICT_RECORD.MATTER_STATUS to matterStatus,
        CONFLICT_RECORD.DATE_OPENED to dateOpened,
        CONFLICT_RECORD.DATE_CLOSED to dateClosed,
        CONFLICT_RECORD.RESPONSIBLE_LAWYER to responsibleLawyer,
        CONFLICT_RECORD.ALIASES to aliases.toTypedArray(),
        CONFLICT_RECORD.NOTES to notes,
    )

internal fun ConflictRecordRecord.toValues() =
    ConflictRecordValues(
        name = name,
        entityType = entityType,
        relationship = relationship,
        fileNumber = fileNumber,
        matterStatus = matterStatus,
        dateOpened = dateOpened,
        dateClosed = dateClosed,
        responsibleLawyer = responsibleLawyer,
        aliases = aliases.orEmpty().filterNotNull(),
        notes = notes,
    )

private fun ConflictRecordRecord.toView() =
    ConflictRecordView(
        id = id!!,
        name = name!!,
        entityType = entityType?.literal,
        relationship = relationship!!.literal,
        fileNumber = fileNumber,
        matterStatus = matterStatus?.literal,
        dateOpened = dateOpened,
        dateClosed = dateClosed,
        responsibleLawyer = responsibleLawyer,
        aliases = aliases.orEmpty().filterNotNull(),
        notes = notes,
        importId = importId,
        createdBy = createdBy!!,
        createdAt = createdAt!!,
        updatedBy = updatedBy,
        updatedAt = updatedAt!!,
        deletedAt = deletedAt,
    )
