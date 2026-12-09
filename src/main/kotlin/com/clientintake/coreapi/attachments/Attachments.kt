package com.clientintake.coreapi.attachments

import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.auth.fetchFirmOwned
import com.clientintake.coreapi.db.P0_FIRM_ID
import com.clientintake.coreapi.db.dbNowPlus
import com.clientintake.coreapi.db.jooq.enums.AttachmentCategory
import com.clientintake.coreapi.db.jooq.enums.ScanStatus
import com.clientintake.coreapi.db.jooq.tables.references.ATTACHMENT
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.error.ApiException
import com.clientintake.coreapi.error.FieldError
import com.clientintake.coreapi.jobs.JobQueue
import io.micronaut.http.HttpStatus
import jakarta.inject.Singleton
import jakarta.validation.Validator
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.slf4j.LoggerFactory
import java.util.UUID

/** An attachment row waiting for its file, and where to send the file. */
class UploadTicket(
    val attachmentId: UUID,
    val mime: String,
    val upload: SignedUrl,
)

/**
 * Attachment uploads, links, and downloads (PRI-23, F3). An upload creates the row first (scan status `pending`) and
 * hands out a signed PUT URL; the intake then links the row to its submission. A cleanup job, queued with the row,
 * removes it and its file if no intake links it within the link window.
 */
@Singleton
class Attachments(
    private val dsl: DSLContext,
    private val storage: AttachmentStorage,
    private val jobQueue: JobQueue,
    private val settings: AttachmentSettings,
    private val validator: Validator,
) {
    private val log = LoggerFactory.getLogger(Attachments::class.java)

    /**
     * Checks the declared type, size, and category (422 `VALIDATION_FAILED`, every field at once) before anything is stored or
     * signed, then creates the attachment for the P0 firm with its cleanup job, and signs the upload URL.
     */
    fun createUpload(request: AttachmentUploadRequest): UploadTicket {
        val mime = request.mimeType?.trim()?.lowercase()
        val errors = validator.validate(request).map { FieldError(it.propertyPath.last().name, it.message) }.toMutableList()
        if (!mime.isNullOrEmpty() && mime !in ALLOWED_ATTACHMENT_TYPES) {
            errors += FieldError("mimeType", "must be one of ${ALLOWED_ATTACHMENT_TYPES.keys.joinToString()}")
        }
        if (request.size != null && request.size > settings.maxSize) {
            errors += FieldError("size", "must be at most ${settings.maxSize} bytes")
        }
        val category = AttachmentCategory.entries.firstOrNull { it.literal == request.category?.trim() }
        if (!request.category.isNullOrBlank() && category == null) {
            errors += FieldError("category", "must be one of ${AttachmentCategory.entries.joinToString { it.literal }}")
        }
        if (errors.isNotEmpty()) throw validationFailed(errors)

        // Random, and unrelated to the attachment ID, the filename, or the client (LLD §10).
        val key = "attachments/${UUID.randomUUID()}"
        val id =
            dsl.transactionResult { cfg ->
                val tx = DSL.using(cfg)
                val id =
                    tx
                        .insertInto(ATTACHMENT)
                        .set(ATTACHMENT.FIRM_ID, P0_FIRM_ID)
                        .set(ATTACHMENT.STORAGE_KEY, key)
                        .set(ATTACHMENT.FILENAME, request.filename!!.trim())
                        .set(ATTACHMENT.MIME, mime)
                        .set(ATTACHMENT.SIZE, request.size)
                        .set(ATTACHMENT.CATEGORY, category)
                        .returningResult(ATTACHMENT.ID)
                        .fetchSingle()
                        .value1()!!
                jobQueue.enqueue(tx, ATTACHMENT_CLEANUP_JOB, id, runAfter = settings.linkWindow)
                id
            }
        val upload = storage.uploadUrl(key, mime!!, request.size!!, settings.uploadUrlTtl)
        log.atInfo().addKeyValue("attachmentId", id).log("Attachment upload URL issued")
        return UploadTicket(id, mime, upload)
    }

    /**
     * Locks the attachments in [ids] (in [tx], the intake's transaction) and returns an error per ID that can't be
     * linked: unknown (or another firm's), already linked, expired (older than the link window), or listed twice.
     * Field names are `attachmentIds[i]`. Call [link] with the same IDs once there are none.
     */
    fun linkProblems(
        tx: DSLContext,
        ids: List<UUID>,
    ): List<FieldError> {
        if (ids.isEmpty()) return emptyList()
        val expired = DSL.field(ATTACHMENT.CREATED_AT.le(dbNowPlus(settings.linkWindow.negated())))
        val rows =
            tx
                .select(ATTACHMENT.ID, ATTACHMENT.SUBMISSION_ID, expired)
                .from(ATTACHMENT)
                .where(ATTACHMENT.ID.`in`(ids), ATTACHMENT.FIRM_ID.eq(P0_FIRM_ID))
                .orderBy(ATTACHMENT.ID) // one lock order, so concurrent intakes can't deadlock
                .forUpdate()
                .fetchMap(ATTACHMENT.ID)
        return ids.mapIndexedNotNull { index, id ->
            val row = rows[id]
            val problem =
                when {
                    ids.indexOf(id) != index -> "is listed more than once"
                    row == null -> "is not a known attachment"
                    row.get(ATTACHMENT.SUBMISSION_ID) != null -> "is already linked to a submission"
                    row.get(expired) == true -> "has expired; upload the file again"
                    else -> null
                }
            problem?.let { FieldError("attachmentIds[$index]", it) }
        }
    }

    /**
     * Links [ids] to [submissionId] and queues each one's malware scan. Only after [linkProblems] found none, in the
     * same transaction.
     */
    fun link(
        tx: DSLContext,
        ids: List<UUID>,
        submissionId: UUID,
    ) {
        if (ids.isEmpty()) return
        val linked =
            tx
                .update(ATTACHMENT)
                .set(ATTACHMENT.SUBMISSION_ID, submissionId)
                .where(ATTACHMENT.ID.`in`(ids), ATTACHMENT.SUBMISSION_ID.isNull)
                .execute()
        check(linked == ids.size) { "attachments changed after linkProblems" }
        // Scanned before any firm user can open them (PRI-27), queued with the link so it can't be lost.
        for (id in ids) jobQueue.enqueue(tx, ATTACHMENT_SCAN_JOB, id)
    }

    /**
     * A signed download URL for a firm user: 404 for an unknown submission or an attachment not on it, 403 for
     * another firm's submission, 409 `INVALID_STATE` unless the malware scan found the file `clean`.
     */
    fun downloadUrl(
        user: CurrentUser,
        submissionId: UUID,
        attachmentId: UUID,
    ): SignedUrl {
        dsl.fetchFirmOwned(SUBMISSION, SUBMISSION.ID, SUBMISSION.FIRM_ID, submissionId, user)
        val row =
            dsl
                .select(ATTACHMENT.STORAGE_KEY, ATTACHMENT.MIME, ATTACHMENT.SCAN_STATUS)
                .from(ATTACHMENT)
                .where(ATTACHMENT.ID.eq(attachmentId), ATTACHMENT.SUBMISSION_ID.eq(submissionId), ATTACHMENT.FIRM_ID.eq(user.firmId))
                .fetchOne() ?: throw ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Not found")
        val (key, mime, scanStatus) = row
        if (scanStatus != ScanStatus.CLEAN) {
            throw ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "The attachment can be downloaded only once its malware scan is clean")
        }
        val extension = ALLOWED_ATTACHMENT_TYPES[mime] ?: "bin"
        val url = storage.downloadUrl(key!!, mime!!, "$attachmentId.$extension", settings.downloadUrlTtl)
        log
            .atInfo()
            .addKeyValue("attachmentId", attachmentId)
            .addKeyValue("userId", user.id)
            .log("Attachment download URL issued")
        return url
    }

    private fun validationFailed(errors: List<FieldError>) =
        ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "Request validation failed", errors.sortedBy { it.field })
}
