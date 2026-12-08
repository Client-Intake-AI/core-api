package com.clientintake.coreapi.attachments

import com.clientintake.coreapi.db.jooq.tables.references.ATTACHMENT
import com.clientintake.coreapi.jobs.Job
import com.clientintake.coreapi.jobs.JobHandler
import jakarta.inject.Singleton
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.slf4j.LoggerFactory

/** Job type of [AttachmentCleanup]; the entity is an attachment. */
const val ATTACHMENT_CLEANUP_JOB = "attachment_cleanup"

/**
 * Removes an upload no intake linked (PRI-23). Queued with every attachment to run when its link window ends, by
 * which time linking it is refused. A linked or already removed attachment is left alone, so a re-run is harmless.
 *
 * The row is locked while the file is deleted, so an intake can't link it halfway. The file goes first: if the row's
 * delete then fails, the retry finds no file and deletes the row.
 */
@Singleton
class AttachmentCleanup(
    private val dsl: DSLContext,
    private val storage: AttachmentStorage,
) : JobHandler {
    private val log = LoggerFactory.getLogger(AttachmentCleanup::class.java)

    override val type = ATTACHMENT_CLEANUP_JOB

    override fun handle(job: Job) {
        val removed =
            dsl.transactionResult { cfg ->
                val tx = DSL.using(cfg)
                val row =
                    tx
                        .select(ATTACHMENT.SUBMISSION_ID, ATTACHMENT.STORAGE_KEY)
                        .from(ATTACHMENT)
                        .where(ATTACHMENT.ID.eq(job.entityId))
                        .forUpdate()
                        .fetchOne()
                if (row == null || row.value1() != null) return@transactionResult false
                storage.delete(row.value2()!!)
                tx.deleteFrom(ATTACHMENT).where(ATTACHMENT.ID.eq(job.entityId)).execute()
                true
            }
        if (removed) log.atInfo().addKeyValue("attachmentId", job.entityId).log("Unlinked attachment removed")
    }
}
