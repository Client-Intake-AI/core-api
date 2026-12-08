package com.clientintake.coreapi.attachments

import com.clientintake.coreapi.audit.AuditAction
import com.clientintake.coreapi.audit.AuditActor
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.audit.AuditName
import com.clientintake.coreapi.db.jooq.enums.ScanStatus
import com.clientintake.coreapi.db.jooq.tables.references.ATTACHMENT
import com.clientintake.coreapi.jobs.Job
import com.clientintake.coreapi.jobs.JobFailedException
import com.clientintake.coreapi.jobs.JobHandler
import jakarta.inject.Singleton
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.slf4j.LoggerFactory
import java.io.BufferedInputStream

/** Job type of [AttachmentScan]; the entity is an attachment. Queued when an intake links the attachment. */
const val ATTACHMENT_SCAN_JOB = "attachment_scan"

/** Why a file was marked `infected`: audit metadata `scanFinding`. */
enum class ScanFinding(
    override val auditName: String,
) : AuditName {
    /** The scanner found malware. */
    MALWARE("malware"),

    /** The file's first bytes aren't the type the client declared (or any allowed type). */
    TYPE_MISMATCH("type_mismatch"),
}

/**
 * Scans a linked attachment before firm users can open it (PRI-27, LLD §10). The file is streamed from the bucket to
 * the [AttachmentScanner], and its first bytes are compared with the declared type. Then, in one transaction:
 *
 * - nothing found: `clean`, and the download URL endpoint serves it;
 * - malware or a type mismatch: `infected`, with one `attachment_infected` event (metadata `submissionId`,
 *   `scanFinding`), then the file is deleted from the bucket. The row stays, so the submission shows what was refused.
 *
 * A scanner outage or a missing file fails the attempt (`SCANNER_UNAVAILABLE`, `SCANNER_ERROR`, `FILE_MISSING`) and
 * the queue retries; after the last attempt [onFailed] sets `failed`. The file is never `clean` without a verdict, and
 * the submission is never touched. Idempotent: only a `pending` attachment is scanned, and an `infected` one only has
 * its file deleted again (in case a crash came between the commit and the delete).
 */
@Singleton
class AttachmentScan(
    private val dsl: DSLContext,
    private val storage: AttachmentStorage,
    private val scanner: AttachmentScanner,
    private val auditLog: AuditLog,
) : JobHandler {
    private val log = LoggerFactory.getLogger(AttachmentScan::class.java)

    override val type = ATTACHMENT_SCAN_JOB

    override fun handle(job: Job) {
        val row =
            dsl
                .select(ATTACHMENT.FIRM_ID, ATTACHMENT.SUBMISSION_ID, ATTACHMENT.STORAGE_KEY, ATTACHMENT.MIME, ATTACHMENT.SCAN_STATUS)
                .from(ATTACHMENT)
                .where(ATTACHMENT.ID.eq(job.entityId))
                .fetchOne() ?: return
        val (firmId, submissionId, key, mime, status) = row
        when (status) {
            ScanStatus.PENDING -> {}
            ScanStatus.INFECTED -> {
                storage.delete(key!!)
                return
            }
            else -> return
        }
        // Queued only at link time, so the attachment is on a submission.
        if (submissionId == null) return

        val finding = inspect(key!!, mime!!)
        val recorded =
            dsl.transactionResult { cfg ->
                val tx = DSL.using(cfg)
                val current =
                    tx
                        .select(ATTACHMENT.SCAN_STATUS)
                        .from(ATTACHMENT)
                        .where(ATTACHMENT.ID.eq(job.entityId))
                        .forUpdate()
                        .fetchOne(ATTACHMENT.SCAN_STATUS)
                if (current != ScanStatus.PENDING) return@transactionResult false
                tx
                    .update(ATTACHMENT)
                    .set(ATTACHMENT.SCAN_STATUS, if (finding == null) ScanStatus.CLEAN else ScanStatus.INFECTED)
                    .where(ATTACHMENT.ID.eq(job.entityId))
                    .execute()
                if (finding != null) {
                    auditLog.record(
                        tx,
                        AuditActor(firmId!!, null),
                        AuditAction.ATTACHMENT_INFECTED,
                        AuditEntity.ATTACHMENT,
                        job.entityId,
                        mapOf("submissionId" to submissionId, "scanFinding" to finding),
                    )
                }
                true
            }
        if (!recorded) return
        // After the commit: if this delete fails, the retry sees `infected` and deletes again.
        if (finding != null) storage.delete(key)
        log
            .atInfo()
            .addKeyValue("attachmentId", job.entityId)
            .addKeyValue("scanStatus", if (finding == null) "clean" else "infected")
            .addKeyValue("scanFinding", finding?.auditName)
            .log("Attachment scanned")
    }

    /** Sets `failed` once the scan has no attempts left. A `failed` file is never downloadable. */
    override fun onFailed(job: Job) {
        val updated =
            dsl
                .update(ATTACHMENT)
                .set(ATTACHMENT.SCAN_STATUS, ScanStatus.FAILED)
                .where(ATTACHMENT.ID.eq(job.entityId), ATTACHMENT.SCAN_STATUS.eq(ScanStatus.PENDING))
                .execute()
        if (updated > 0) log.atWarn().addKeyValue("attachmentId", job.entityId).log("Attachment scan failed")
    }

    /** The reason to refuse the file, or null when it is clean. */
    private fun inspect(
        key: String,
        declaredMime: String,
    ): ScanFinding? {
        val file = storage.open(key) ?: throw JobFailedException("FILE_MISSING")
        val (verdict, header) =
            BufferedInputStream(file).use { input ->
                input.mark(FILE_SIGNATURE_LENGTH)
                val header = input.readNBytes(FILE_SIGNATURE_LENGTH)
                input.reset()
                val verdict =
                    try {
                        scanner.scan(input)
                    } catch (e: ScannerException) {
                        throw JobFailedException(e.code, e)
                    }
                verdict to header
            }
        return when {
            verdict == ScanVerdict.INFECTED -> ScanFinding.MALWARE
            detectFileType(header) != declaredMime -> ScanFinding.TYPE_MISMATCH
            else -> null
        }
    }
}
