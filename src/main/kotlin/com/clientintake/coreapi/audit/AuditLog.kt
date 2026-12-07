package com.clientintake.coreapi.audit

import com.clientintake.coreapi.db.jooq.tables.references.AUDIT_LOG
import jakarta.inject.Singleton
import org.jooq.DSLContext
import org.jooq.EnumType
import org.jooq.Field
import org.jooq.JSONB
import org.jooq.impl.DSL
import java.time.OffsetDateTime
import java.util.UUID

/** Who performed an action. [userId] is null for system actions (worker jobs, public intake). */
data class AuditActor(
    val firmId: UUID,
    val userId: UUID?,
)

data class AuditEvent(
    val id: UUID,
    val firmId: UUID,
    val actorId: UUID?,
    val action: AuditAction,
    val entity: AuditEntity,
    val entityId: UUID,
    val metadata: JSONB,
    val createdAt: OffsetDateTime,
)

/**
 * The append-only audit trail (LLD §3.2). The database rejects UPDATE, DELETE, and TRUNCATE on `audit_log`
 * (changelog 0002), so the only operations are [record] and [eventsFor].
 */
@Singleton
class AuditLog {
    /**
     * Appends one event and returns its ID. Pass the [DSLContext] of the transaction that makes the change being
     * recorded, so the event is committed or rolled back with it.
     *
     * [metadata] keys must be in [AUDIT_METADATA_KEYS]; values must be UUIDs, integers, booleans, database enums,
     * [AuditName] enums, or lists of those. Free text is refused so client data can't reach the log.
     * Throws [IllegalArgumentException] otherwise.
     */
    fun record(
        tx: DSLContext,
        actor: AuditActor,
        action: AuditAction,
        entity: AuditEntity,
        entityId: UUID,
        metadata: Map<String, Any> = emptyMap(),
    ): UUID {
        validateAuditMetadata(metadata)
        return tx
            .insertInto(AUDIT_LOG)
            .set(AUDIT_LOG.FIRM_ID, actor.firmId)
            .set(AUDIT_LOG.ACTOR_ID, actor.userId)
            .set(AUDIT_LOG.ACTION, action.value)
            .set(AUDIT_LOG.ENTITY, entity.value)
            .set(AUDIT_LOG.ENTITY_ID, entityId)
            .set(AUDIT_LOG.METADATA, metadataJson(metadata))
            // Wall-clock time rather than now() keeps several events written in one transaction in order.
            .set(AUDIT_LOG.CREATED_AT, DSL.field("clock_timestamp()", OffsetDateTime::class.java))
            .returningResult(AUDIT_LOG.ID)
            .fetchSingle()
            .value1()!!
    }

    /** Events for one entity in a firm, oldest first. Internal: for tests and later admin use. */
    fun eventsFor(
        dsl: DSLContext,
        firmId: UUID,
        entity: AuditEntity,
        entityId: UUID,
    ): List<AuditEvent> =
        dsl
            .selectFrom(AUDIT_LOG)
            .where(AUDIT_LOG.FIRM_ID.eq(firmId))
            .and(AUDIT_LOG.ENTITY.eq(entity.value))
            .and(AUDIT_LOG.ENTITY_ID.eq(entityId))
            .orderBy(AUDIT_LOG.CREATED_AT, AUDIT_LOG.ID)
            .fetch { row ->
                AuditEvent(
                    id = row.id!!,
                    firmId = row.firmId!!,
                    actorId = row.actorId,
                    action = AuditAction.fromValue(row.action!!),
                    entity = AuditEntity.fromValue(row.entity!!),
                    entityId = row.entityId!!,
                    metadata = row.metadata!!,
                    createdAt = row.createdAt!!,
                )
            }

    // Built by Postgres from bind values, so nothing is concatenated into JSON by hand.
    private fun metadataJson(metadata: Map<String, Any>) =
        DSL.jsonbObject(
            metadata.map { (key, value) ->
                DSL.jsonEntry(key, jsonValue(value))
            },
        )

    private fun jsonValue(value: Any): Field<*> =
        when (value) {
            is List<*> -> DSL.jsonbArray(value.map { jsonValue(it!!) })
            is EnumType -> DSL.value(value.literal)
            is AuditName -> DSL.value(value.auditName)
            else -> DSL.value(value)
        }
}

/** Rejects keys outside [AUDIT_METADATA_KEYS] and values that could carry free text. Messages name keys only. */
internal fun validateAuditMetadata(metadata: Map<String, Any>) {
    val unknown = metadata.keys - AUDIT_METADATA_KEYS
    require(unknown.isEmpty()) { "Audit metadata keys not allowed: ${unknown.sorted()}" }
    metadata.forEach { (key, value) ->
        require(isAuditScalar(value) || (value is List<*> && value.all { it != null && isAuditScalar(it) })) {
            "Audit metadata '$key' must be a UUID, integer, boolean, enum, or a list of those, not ${value::class.simpleName}"
        }
    }
}

private fun isAuditScalar(value: Any) =
    value is UUID || value is Int || value is Long || value is Boolean || value is EnumType || (value is AuditName && value is Enum<*>)
