package com.clientintake.coreapi.conflicts

import com.clientintake.coreapi.auth.CurrentUser
import com.clientintake.coreapi.auth.fetchFirmOwned
import com.clientintake.coreapi.db.jooq.enums.ConflictStatus
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.error.ErrorResponse
import com.clientintake.coreapi.jobs.JobQueue
import io.micronaut.http.HttpStatus
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.Post
import io.micronaut.http.annotation.Status
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.micronaut.security.annotation.Secured
import io.micronaut.security.rules.SecurityRule
import io.micronaut.serde.annotation.Serdeable
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.util.UUID

@Serdeable
data class ConflictCheckAccepted(
    /** The queued conflict check job. If one was already queued or running, it is that job. */
    val jobId: UUID,
)

/** Manual re-run of a submission's conflict check (F12, LLD §8.2). Lawyers only. */
@Controller("/submissions")
@Tag(name = "conflicts")
@Secured(SecurityRule.IS_AUTHENTICATED)
@SecurityRequirement(name = "firebase")
open class ConflictCheckController(
    private val dsl: DSLContext,
    private val jobQueue: JobQueue,
) {
    @Post("/{id}/conflicts/check")
    @Status(HttpStatus.ACCEPTED)
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Operation(
        operationId = "recheckConflicts",
        summary =
            "Re-run the conflict check. Sets `conflictStatus` to `pending` and queues the check; if one is already " +
                "queued or running, no second check is queued.",
    )
    @ApiResponse(responseCode = "202", description = "Check queued")
    @ApiResponse(
        responseCode = "401",
        description = "Missing or invalid token",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "403",
        description = "Not a lawyer, or the submission belongs to another firm",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    @ApiResponse(
        responseCode = "404",
        description = "No such submission",
        content = [Content(schema = Schema(implementation = ErrorResponse::class))],
    )
    open fun recheck(
        @PathVariable id: UUID,
        user: CurrentUser,
    ): ConflictCheckAccepted {
        user.requireLawyer()
        return dsl.transactionResult { cfg ->
            val tx = DSL.using(cfg)
            tx.fetchFirmOwned(SUBMISSION, SUBMISSION.ID, SUBMISSION.FIRM_ID, id, user)
            ConflictCheckAccepted(queueCheck(tx, id))
        }
    }

    /**
     * Queues a check and sets `pending`, or returns the job already pending or running (no second job). Calls itself
     * again in the rare case that the active job finished between the two lookups.
     */
    private fun queueCheck(
        tx: DSLContext,
        id: UUID,
    ): UUID {
        jobQueue.enqueue(tx, CONFLICT_CHECK_JOB, id)?.let { jobId ->
            tx
                .update(SUBMISSION)
                .set(SUBMISSION.CONFLICT_STATUS, ConflictStatus.PENDING)
                .where(SUBMISSION.ID.eq(id))
                .execute()
            return jobId
        }
        return jobQueue.activeJob(tx, CONFLICT_CHECK_JOB, id) ?: queueCheck(tx, id)
    }
}
