package com.clientintake.coreapi.audit

/**
 * Every action the audit log accepts (LLD §3.2, §8.4, §8.5). The database's `audit_log_known_action` check
 * constraint holds the same list: adding an action needs a new constant here and a changeset that replaces it.
 */
enum class AuditAction {
    SUBMISSION_ASSIGNED,
    SUBMISSION_ACCEPTED,
    SUBMISSION_DECLINED,
    CONFLICT_RESOLVED,
    SUBMISSION_AUTHORIZED,
    SUBMISSION_REOPENED_FOR_CONFLICTS,
    DRAFT_REQUESTED,
    DRAFT_COMPLETED,
    DRAFT_CERTIFIED,
    DRAFT_DOWNLOADED,
    CONFLICT_RECORD_CREATED,
    CONFLICT_RECORD_UPDATED,
    CONFLICT_RECORD_DELETED,
    CONFLICT_IMPORT_COMMITTED,
    ATTACHMENT_INFECTED,
    USER_REGISTERED,
    USER_APPROVED,
    USER_REJECTED,
    ;

    /** The value stored in `audit_log.action`. */
    val value: String = name.lowercase()

    companion object {
        fun fromValue(value: String): AuditAction = entries.first { it.value == value }
    }
}

/** The kind of row an event is about. Stored in `audit_log.entity` as the table name. */
enum class AuditEntity {
    SUBMISSION,
    CONFLICT_MATCH,
    CONFLICT_RECORD,
    CONFLICT_IMPORT,
    DRAFT,
    ATTACHMENT,
    APP_USER,
    ;

    val value: String = name.lowercase()

    companion object {
        fun fromValue(value: String): AuditEntity = entries.first { it.value == value }
    }
}

/**
 * The only metadata keys an event may carry. Each one names an ID, a count, a status, or field names: never client data
 * (LLD §10). Add a key only if its value can never hold intake content, names, contact details, or draft text.
 */
val AUDIT_METADATA_KEYS: Set<String> =
    setOf(
        "submissionId",
        "matchId",
        "matchIds",
        "recordId",
        "importId",
        "draftId",
        "draftVersion",
        "authorizationId",
        "certificationId",
        "assigneeId",
        "fromStatus",
        "toStatus",
        "reasonCode",
        "resolution",
        "rowsAdded",
        "rowsUpdated",
        "rowsFailed",
        "changedFields",
        "scanFinding",
        "role",
    )

/**
 * A name defined in code (such as a field name) that may go into audit metadata, e.g. `changedFields`. Only enums
 * implementing it are accepted, so the stored text is always one of a fixed set and never client data.
 */
interface AuditName {
    val auditName: String
}
