package com.clientintake.coreapi.submission

import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.auth.fetchFirmOwned
import com.clientintake.coreapi.conflicts.recheckNeeded
import com.clientintake.coreapi.db.jooq.enums.ConflictStatus
import com.clientintake.coreapi.db.jooq.enums.MatterType
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import com.clientintake.coreapi.db.jooq.tables.references.APP_USER
import com.clientintake.coreapi.db.jooq.tables.references.ATTACHMENT
import com.clientintake.coreapi.db.jooq.tables.references.CERTIFICATION
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_MATCH
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_RECORD
import com.clientintake.coreapi.db.jooq.tables.references.DRAFT
import com.clientintake.coreapi.db.jooq.tables.references.FIRM
import com.clientintake.coreapi.db.jooq.tables.references.LAWYER_AUTHORIZATION
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.error.ApiException
import com.clientintake.coreapi.error.FieldError
import com.clientintake.coreapi.intake.IntakeQuestion
import io.micronaut.core.type.Argument
import io.micronaut.http.HttpStatus
import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode
import jakarta.inject.Singleton
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.EnumType
import org.jooq.ResultQuery
import org.jooq.impl.DSL
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.util.Base64
import java.util.UUID

const val DEFAULT_PAGE_SIZE = 25
const val MAX_PAGE_SIZE = 100

/** Validated `GET /submissions` parameters. Build with [parse], which reports every bad value in one 422. */
data class SubmissionListQuery(
    val status: SubmissionStatus? = null,
    val conflictStatus: ConflictStatus? = null,
    val assignedTo: UUID? = null,
    val matterType: MatterType? = null,
    val limit: Int = DEFAULT_PAGE_SIZE,
    val after: QueueCursor? = null,
) {
    companion object {
        /**
         * Parses raw query values. Wrong values are 422 `VALIDATION_FAILED` with an error per parameter (not 400),
         * and messages never echo the value.
         */
        fun parse(
            status: String?,
            conflictStatus: String?,
            assignedTo: String?,
            matterType: String?,
            limit: String?,
            cursor: String?,
        ): SubmissionListQuery {
            val errors = mutableListOf<FieldError>()

            // Absent parameters are null; a present one that doesn't parse adds an error for [name].
            fun <T> parseParam(
                name: String,
                raw: String?,
                message: String,
                parse: (String) -> T?,
            ): T? {
                if (raw == null) return null
                return parse(raw) ?: null.also { errors += FieldError(name, message) }
            }

            fun <E : EnumType> parseEnum(
                name: String,
                raw: String?,
                values: List<E>,
            ): E? {
                val message = "must be one of ${values.joinToString { it.literal }}"
                return parseParam(name, raw, message) { v -> values.firstOrNull { it.literal == v } }
            }

            val query =
                SubmissionListQuery(
                    status = parseEnum("status", status, SubmissionStatus.entries),
                    conflictStatus = parseEnum("conflictStatus", conflictStatus, ConflictStatus.entries),
                    assignedTo =
                        parseParam(
                            "assignedTo",
                            assignedTo,
                            "must be a user ID",
                        ) { runCatching { UUID.fromString(it) }.getOrNull() },
                    matterType = parseEnum("matterType", matterType, MatterType.entries),
                    limit =
                        parseParam("limit", limit, "must be a whole number from 1 to $MAX_PAGE_SIZE") {
                            it.toIntOrNull()?.takeIf { n -> n in 1..MAX_PAGE_SIZE }
                        } ?: DEFAULT_PAGE_SIZE,
                    after = parseParam("cursor", cursor, "must be a nextCursor returned by this endpoint") { QueueCursor.decode(it) },
                )
            if (errors.isNotEmpty()) {
                throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "Request validation failed", errors)
            }
            return query
        }
    }
}

/**
 * Keyset position in the queue: the last item's `created_at` and `id`. The next page holds rows strictly after it in
 * `created_at DESC, id DESC` order, so submissions created between page requests never shift later pages.
 * Opaque to clients (base64url).
 */
data class QueueCursor(
    val createdAt: OffsetDateTime,
    val id: UUID,
) {
    fun encode(): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString("${createdAt.withOffsetSameInstant(ZoneOffset.UTC)}|$id".toByteArray())

    companion object {
        fun decode(value: String): QueueCursor? =
            try {
                val (createdAt, id) = String(Base64.getUrlDecoder().decode(value)).split('|').takeIf { it.size == 2 } ?: return null
                QueueCursor(OffsetDateTime.parse(createdAt), UUID.fromString(id))
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: DateTimeParseException) {
                null
            }
    }
}

/** Read side of submissions for the firm portal (PRI-20). Every query is scoped to the signed-in user's firm. */
@Singleton
class SubmissionQueries(
    private val dsl: DSLContext,
    private val jsonMapper: JsonMapper,
) {
    /** One page of the firm's queue, newest first. Never selects answers or other intake content. */
    fun list(
        user: CurrentUser,
        query: SubmissionListQuery,
    ): SubmissionPage {
        val rows = listQuery(dsl, user.firmId, query).fetch()
        val listUpdatedAt = conflictListUpdatedAt(user.firmId)
        val items =
            rows.take(query.limit).map { r ->
                SubmissionSummary(
                    id = r[SUBMISSION.ID]!!,
                    reference = r[SUBMISSION.ID]!!,
                    clientName = r[SUBMISSION.CLIENT_NAME]!!,
                    matterType = r[SUBMISSION.MATTER_TYPE]!!.literal,
                    status = r[SUBMISSION.STATUS]!!.literal,
                    conflictStatus = r[SUBMISSION.CONFLICT_STATUS]!!.literal,
                    conflictCheckedAt = r[SUBMISSION.CONFLICT_CHECKED_AT],
                    recheckNeeded = recheckNeeded(r[SUBMISSION.CONFLICT_STATUS]!!, r[SUBMISSION.CONFLICT_CHECKED_AT], listUpdatedAt),
                    assignedTo = r[SUBMISSION.ASSIGNED_TO],
                    assigneeName = r[APP_USER.NAME],
                    createdAt = r[SUBMISSION.CREATED_AT]!!,
                )
            }
        // One extra row was fetched to learn whether another page exists.
        val next = if (rows.size > query.limit) items.last().let { QueueCursor(it.createdAt, it.id).encode() } else null
        return SubmissionPage(items, next)
    }

    /** Full detail of one submission: 404 if missing, 403 if it belongs to another firm. */
    fun detail(
        user: CurrentUser,
        id: UUID,
    ): SubmissionDetail {
        val s = dsl.fetchFirmOwned(SUBMISSION, SUBMISSION.ID, SUBMISSION.FIRM_ID, id, user)
        val assigneeName =
            s.assignedTo?.let {
                dsl
                    .select(APP_USER.NAME)
                    .from(APP_USER)
                    .where(APP_USER.ID.eq(it))
                    .fetchOne(APP_USER.NAME)
            }
        return SubmissionDetail(
            id = s.id!!,
            reference = s.id!!,
            matterType = s.matterType!!.literal,
            status = s.status!!.literal,
            conflictStatus = s.conflictStatus!!.literal,
            conflictCheckedAt = s.conflictCheckedAt,
            conflictCheckNoOtherParties = s.conflictNoOtherParties!!,
            recheckNeeded = recheckNeeded(s.conflictStatus!!, s.conflictCheckedAt, conflictListUpdatedAt(user.firmId)),
            assignedTo = s.assignedTo,
            assigneeName = assigneeName,
            declineReason = s.declineReason?.literal,
            createdAt = s.createdAt!!,
            client = ClientInfo(s.clientName!!, s.clientEmail!!, s.clientPhone),
            answers = jsonMapper.readValue(s.answers!!.data(), JsonNode::class.java)!!,
            questions = jsonMapper.readValue(s.questions!!.data(), Argument.listOf(IntakeQuestion::class.java))!!,
            disclaimerAcknowledgedAt = s.disclaimerAcknowledgedAt!!,
            attachments = attachments(id, user.firmId),
            conflictMatches = conflictMatches(id),
            authorization = latestAuthorization(id),
            drafts = drafts(id),
        )
    }

    private fun conflictListUpdatedAt(firmId: UUID) =
        dsl
            .select(FIRM.CONFLICT_LIST_UPDATED_AT)
            .from(FIRM)
            .where(FIRM.ID.eq(firmId))
            .fetchOne(FIRM.CONFLICT_LIST_UPDATED_AT)

    // Storage keys are never selected: files are reached only through signed URLs (PRI-23).
    private fun attachments(
        submissionId: UUID,
        firmId: UUID,
    ) = dsl
        .select(
            ATTACHMENT.ID,
            ATTACHMENT.FILENAME,
            ATTACHMENT.MIME,
            ATTACHMENT.SIZE,
            ATTACHMENT.SCAN_STATUS,
            ATTACHMENT.CATEGORY,
            ATTACHMENT.CREATED_AT,
        ).from(ATTACHMENT)
        .where(ATTACHMENT.SUBMISSION_ID.eq(submissionId), ATTACHMENT.FIRM_ID.eq(firmId))
        .orderBy(ATTACHMENT.CREATED_AT, ATTACHMENT.ID)
        .fetch { (id, filename, mime, size, scanStatus, category, createdAt) ->
            AttachmentSummary(id!!, filename!!, mime!!, size!!, scanStatus!!.literal, category?.literal, createdAt!!)
        }

    // Superseded matches are included (with supersededAt) so past resolutions stay explainable.
    private fun conflictMatches(submissionId: UUID) =
        dsl
            .select(
                CONFLICT_MATCH.asterisk(),
                CONFLICT_RECORD.NAME,
                CONFLICT_RECORD.RELATIONSHIP,
                CONFLICT_RECORD.FILE_NUMBER,
                CONFLICT_RECORD.MATTER_STATUS,
                CONFLICT_RECORD.RESPONSIBLE_LAWYER,
            ).from(CONFLICT_MATCH)
            .join(CONFLICT_RECORD)
            .on(CONFLICT_RECORD.ID.eq(CONFLICT_MATCH.RECORD_ID))
            .where(CONFLICT_MATCH.SUBMISSION_ID.eq(submissionId))
            .orderBy(CONFLICT_MATCH.CREATED_AT, CONFLICT_MATCH.ID)
            .fetch { r ->
                ConflictMatchSummary(
                    id = r[CONFLICT_MATCH.ID]!!,
                    enteredName = r[CONFLICT_MATCH.ENTERED_NAME]!!,
                    matchedOn = r[CONFLICT_MATCH.MATCHED_ON]!!.literal,
                    risk = r[CONFLICT_MATCH.RISK]!!.literal,
                    record =
                        ConflictRecordSummary(
                            r[CONFLICT_MATCH.RECORD_ID]!!,
                            r[CONFLICT_RECORD.NAME]!!,
                            r[CONFLICT_RECORD.RELATIONSHIP]!!.literal,
                            r[CONFLICT_RECORD.FILE_NUMBER],
                            r[CONFLICT_RECORD.MATTER_STATUS]?.literal,
                            r[CONFLICT_RECORD.RESPONSIBLE_LAWYER],
                        ),
                    resolution = r[CONFLICT_MATCH.RESOLUTION]?.literal,
                    resolvedBy = r[CONFLICT_MATCH.RESOLVED_BY],
                    resolvedAt = r[CONFLICT_MATCH.RESOLVED_AT],
                    supersededAt = r[CONFLICT_MATCH.SUPERSEDED_AT],
                    createdAt = r[CONFLICT_MATCH.CREATED_AT]!!,
                )
            }

    // A submission re-opened for conflicts and re-authorized has several; the latest is the one in force.
    private fun latestAuthorization(submissionId: UUID) =
        dsl
            .select(
                LAWYER_AUTHORIZATION.ID,
                LAWYER_AUTHORIZATION.LAWYER_ID,
                APP_USER.NAME,
                LAWYER_AUTHORIZATION.LSO_NUMBER,
                LAWYER_AUTHORIZATION.CREATED_AT,
            ).from(LAWYER_AUTHORIZATION)
            .join(APP_USER)
            .on(APP_USER.ID.eq(LAWYER_AUTHORIZATION.LAWYER_ID))
            .where(LAWYER_AUTHORIZATION.SUBMISSION_ID.eq(submissionId))
            .orderBy(LAWYER_AUTHORIZATION.CREATED_AT.desc(), LAWYER_AUTHORIZATION.ID.desc())
            .limit(1)
            .fetchOne { (id, lawyerId, lawyerName, lso, createdAt) ->
                AuthorizationSummary(id!!, lawyerId!!, lawyerName!!, lso!!, createdAt!!)
            }

    // Metadata only: draft text and analysis are served by the draft endpoints (PRI-29, PRI-31).
    private fun drafts(submissionId: UUID) =
        dsl
            .select(DRAFT.ID, DRAFT.VERSION, DRAFT.STATUS, DRAFT.ERROR_CODE, DRAFT.CREATED_AT, CERTIFICATION.CREATED_AT)
            .from(DRAFT)
            .leftJoin(CERTIFICATION)
            .on(CERTIFICATION.DRAFT_ID.eq(DRAFT.ID))
            .where(DRAFT.SUBMISSION_ID.eq(submissionId))
            .orderBy(DRAFT.VERSION.desc())
            .fetch { (id, version, status, errorCode, createdAt, certifiedAt) ->
                DraftSummary(id!!, version!!, status!!.literal, errorCode, createdAt!!, certifiedAt)
            }
}

/**
 * The queue query, newest first. Firm filter and keyset on `(created_at, id)` match `submission_firm_created_idx`;
 * with `status` and `conflictStatus` it can use `submission_queue_idx`. Fetches `limit + 1` rows.
 * Internal so the EXPLAIN test checks the exact query the endpoint runs.
 */
internal fun listQuery(
    dsl: DSLContext,
    firmId: UUID,
    query: SubmissionListQuery,
): ResultQuery<*> {
    val conditions =
        listOfNotNull<Condition>(
            SUBMISSION.FIRM_ID.eq(firmId),
            query.status?.let { SUBMISSION.STATUS.eq(it) },
            query.conflictStatus?.let { SUBMISSION.CONFLICT_STATUS.eq(it) },
            query.assignedTo?.let { SUBMISSION.ASSIGNED_TO.eq(it) },
            query.matterType?.let { SUBMISSION.MATTER_TYPE.eq(it) },
            query.after?.let { DSL.row(SUBMISSION.CREATED_AT, SUBMISSION.ID).lt(it.createdAt, it.id) },
        )
    return dsl
        .select(
            SUBMISSION.ID,
            SUBMISSION.CLIENT_NAME,
            SUBMISSION.MATTER_TYPE,
            SUBMISSION.STATUS,
            SUBMISSION.CONFLICT_STATUS,
            SUBMISSION.CONFLICT_CHECKED_AT,
            SUBMISSION.ASSIGNED_TO,
            APP_USER.NAME,
            SUBMISSION.CREATED_AT,
        ).from(SUBMISSION)
        .leftJoin(APP_USER)
        .on(APP_USER.ID.eq(SUBMISSION.ASSIGNED_TO))
        .where(conditions)
        .orderBy(SUBMISSION.CREATED_AT.desc(), SUBMISSION.ID.desc())
        .limit(query.limit + 1)
}
