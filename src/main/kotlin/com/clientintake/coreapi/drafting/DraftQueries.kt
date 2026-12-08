package com.clientintake.coreapi.drafting

import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditActor
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.auth.fetchFirmOwned
import com.clientintake.coreapi.db.jooq.enums.DraftStatus
import com.clientintake.coreapi.db.jooq.tables.references.CERTIFICATION
import com.clientintake.coreapi.db.jooq.tables.references.DRAFT
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.error.ApiException
import com.clientintake.coreapi.error.FieldError
import com.clientintake.coreapi.guard.GuardContext
import com.clientintake.coreapi.jobs.JobQueue
import com.clientintake.coreapi.submission.DEFAULT_PAGE_SIZE
import com.clientintake.coreapi.submission.DraftSummary
import com.clientintake.coreapi.submission.MAX_PAGE_SIZE
import io.micronaut.http.HttpStatus
import io.micronaut.json.JsonMapper
import jakarta.inject.Singleton
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.util.Base64
import java.util.UUID

/**
 * Shown at the top of a draft's body until a lawyer certifies it (LLD §4). The DOCX download (PRI-31) has none: only
 * certified drafts can be downloaded.
 */
const val DRAFT_LABEL = "DRAFT: prepared with AI assistance for review by a licensed lawyer. Not certified. Not for filing."

/** Validated `GET /submissions/:id/drafts` parameters: newest version first, keyset on the version number. */
data class DraftListQuery(
    val limit: Int = DEFAULT_PAGE_SIZE,
    /** Versions below this one; null for the first page. */
    val beforeVersion: Int? = null,
) {
    companion object {
        /** Bad values are 422 `VALIDATION_FAILED` with an error per parameter; messages never echo the value. */
        fun parse(
            limit: String?,
            cursor: String?,
        ): DraftListQuery {
            val errors = mutableListOf<FieldError>()
            val parsedLimit =
                limit?.let { raw ->
                    raw.toIntOrNull()?.takeIf { it in 1..MAX_PAGE_SIZE }
                        ?: null.also { errors += FieldError("limit", "must be a whole number from 1 to $MAX_PAGE_SIZE") }
                }
            val before =
                cursor?.let { raw ->
                    decodeCursor(raw) ?: null.also { errors += FieldError("cursor", "must be a nextCursor returned by this endpoint") }
                }
            if (errors.isNotEmpty()) {
                throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "Request validation failed", errors)
            }
            return DraftListQuery(parsedLimit ?: DEFAULT_PAGE_SIZE, before)
        }

        internal fun encodeCursor(version: Int): String = Base64.getUrlEncoder().withoutPadding().encodeToString("v$version".toByteArray())

        internal fun decodeCursor(value: String): Int? =
            try {
                String(Base64.getUrlDecoder().decode(value)).removePrefix("v").toIntOrNull()?.takeIf { it > 0 }
            } catch (_: IllegalArgumentException) {
                null
            }
    }
}

/** Draft requests and reads (PRI-29). Every read is scoped to the signed-in user's firm. */
@Singleton
class DraftQueries(
    private val dsl: DSLContext,
    private val jobQueue: JobQueue,
    private val auditLog: AuditLog,
    private val jsonMapper: JsonMapper,
) {
    /**
     * The gated handler of `POST /submissions/:id/draft`, run inside the guard's transaction with the submission
     * locked: inserts the next version as `queued`, enqueues [DRAFT_GENERATION_JOB], and records `draft_requested`,
     * all in that transaction. If a draft is already queued or running, returns it and changes nothing, so a
     * repeated request doesn't pay for a second model call.
     */
    fun request(
        ctx: GuardContext,
        placeOfTrial: String?,
        simplified: Boolean,
    ): DraftAccepted {
        val submissionId = ctx.submission.id!!
        ctx.tx
            .select(DRAFT.ID, DRAFT.VERSION)
            .from(DRAFT)
            .where(DRAFT.SUBMISSION_ID.eq(submissionId))
            .and(DRAFT.STATUS.`in`(DraftStatus.QUEUED, DraftStatus.RUNNING))
            .fetchOne()
            ?.let { (id, version) -> return DraftAccepted(id!!, version!!) }

        val version =
            ctx.tx
                .select(DSL.coalesce(DSL.max(DRAFT.VERSION), 0))
                .from(DRAFT)
                .where(DRAFT.SUBMISSION_ID.eq(submissionId))
                .fetchSingle()
                .value1()!! + 1
        val draftId =
            ctx.tx
                .insertInto(DRAFT)
                .set(DRAFT.SUBMISSION_ID, submissionId)
                .set(DRAFT.VERSION, version)
                .set(DRAFT.PLACE_OF_TRIAL, placeOfTrial?.trim()?.ifEmpty { null })
                .set(DRAFT.SIMPLIFIED, simplified)
                .returningResult(DRAFT.ID)
                .fetchSingle()
                .value1()!!
        jobQueue.enqueue(ctx.tx, DRAFT_GENERATION_JOB, draftId)
        auditLog.record(
            ctx.tx,
            AuditActor(ctx.user.firmId, ctx.user.id),
            AuditAction.DRAFT_REQUESTED,
            AuditEntity.DRAFT,
            draftId,
            mapOf("submissionId" to submissionId, "draftVersion" to version),
        )
        return DraftAccepted(draftId, version)
    }

    /** One draft with its analysis and body: 404 if missing, 403 if its submission belongs to another firm. */
    fun detail(
        user: CurrentUser,
        id: UUID,
    ): DraftDetail {
        val row =
            dsl
                .select(DRAFT.asterisk(), SUBMISSION.FIRM_ID, CERTIFICATION.CREATED_AT)
                .from(DRAFT)
                .join(SUBMISSION)
                .on(SUBMISSION.ID.eq(DRAFT.SUBMISSION_ID))
                .leftJoin(CERTIFICATION)
                .on(CERTIFICATION.DRAFT_ID.eq(DRAFT.ID))
                .where(DRAFT.ID.eq(id))
                .fetchOne()
        user.requireSameFirm(row?.get(SUBMISSION.FIRM_ID))
        val draft = row!!.into(DRAFT)
        val certifiedAt = row[CERTIFICATION.CREATED_AT]
        val analysis = draft.analysis?.let { jsonMapper.readValue(it.data(), DraftAnalysis::class.java) }
        return DraftDetail(
            id = draft.id!!,
            submissionId = draft.submissionId!!,
            version = draft.version!!,
            status = draft.status!!.literal,
            errorCode = draft.errorCode,
            placeOfTrial = draft.placeOfTrial,
            simplified = draft.simplified!!,
            model = draft.model,
            provider = draft.provider,
            promptVersion = draft.promptVersion,
            templateVersion = draft.templateVersion,
            createdAt = draft.createdAt!!,
            certifiedAt = certifiedAt,
            analysis = analysis,
            factsToObtain = analysis?.gaps,
            body = draft.body?.let { if (certifiedAt == null) "$DRAFT_LABEL\n\n$it" else it },
        )
    }

    /** A submission's draft versions, newest first, metadata only: 404 if missing, 403 if another firm's. */
    fun list(
        user: CurrentUser,
        submissionId: UUID,
        query: DraftListQuery,
    ): DraftPage {
        dsl.fetchFirmOwned(SUBMISSION, SUBMISSION.ID, SUBMISSION.FIRM_ID, submissionId, user)
        val rows =
            dsl
                .select(DRAFT.ID, DRAFT.VERSION, DRAFT.STATUS, DRAFT.ERROR_CODE, DRAFT.CREATED_AT, CERTIFICATION.CREATED_AT)
                .from(DRAFT)
                .leftJoin(CERTIFICATION)
                .on(CERTIFICATION.DRAFT_ID.eq(DRAFT.ID))
                .where(DRAFT.SUBMISSION_ID.eq(submissionId))
                .and(query.beforeVersion?.let { DRAFT.VERSION.lt(it) } ?: DSL.noCondition())
                .orderBy(DRAFT.VERSION.desc())
                .limit(query.limit + 1)
                .fetch { (id, version, status, errorCode, createdAt, certifiedAt) ->
                    DraftSummary(id!!, version!!, status!!.literal, errorCode, createdAt!!, certifiedAt)
                }
        val items = rows.take(query.limit)
        // One extra row was fetched to learn whether another page exists.
        val next = if (rows.size > query.limit) DraftListQuery.encodeCursor(items.last().version) else null
        return DraftPage(items, next)
    }
}
