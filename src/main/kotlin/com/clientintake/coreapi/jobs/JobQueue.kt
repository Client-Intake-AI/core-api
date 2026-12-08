package com.clientintake.coreapi.jobs

import com.clientintake.coreapi.db.dbNowPlus
import com.clientintake.coreapi.db.jooq.enums.JobStatus
import com.clientintake.coreapi.db.jooq.tables.references.JOB
import jakarta.inject.Singleton
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.time.Duration
import java.util.UUID

/** A claimed job, as handed to its [JobHandler]. [attempt] starts at 1. */
data class Job(
    val id: UUID,
    val type: String,
    val entityId: UUID,
    val attempt: Int,
)

/** Monitoring counts (LLD §11). [depth] is jobs waiting to run, including ones waiting for a retry. */
data class QueueStats(
    val depth: Int,
    val running: Int,
    val failed: Int,
)

const val DEFAULT_MAX_ATTEMPTS = 5

private val JOB_TYPE = Regex("^[a-z][a-z0-9_]*$")
private val ACTIVE = listOf(JobStatus.PENDING, JobStatus.RUNNING)

/**
 * The Postgres-backed job queue (PRI-14). [enqueue] is for any code that triggers background work; the rest is used
 * by [JobWorker]. All times come from the database clock, so workers on different hosts agree.
 */
@Singleton
class JobQueue {
    /**
     * Adds a job for [entityId] and returns its ID, or null when an active (pending or running) job of the same
     * [type] for the same entity already exists. Pass the [DSLContext] of the transaction that makes the triggering
     * write, so the job is committed or rolled back with it (CLAUDE.md rule 6). The job runs [runAfter] from now
     * at the earliest (now by default).
     */
    fun enqueue(
        tx: DSLContext,
        type: String,
        entityId: UUID,
        maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
        runAfter: Duration = Duration.ZERO,
    ): UUID? {
        require(type.matches(JOB_TYPE)) { "Job type must be lower_snake_case" }
        require(maxAttempts > 0) { "maxAttempts must be positive" }
        require(!runAfter.isNegative) { "runAfter must not be negative" }
        return tx
            .insertInto(JOB)
            .set(JOB.TYPE, type)
            .set(JOB.ENTITY_ID, entityId)
            .set(JOB.MAX_ATTEMPTS, maxAttempts)
            .set(JOB.RUN_AT, dbNowPlus(runAfter))
            .onConflict(JOB.TYPE, JOB.ENTITY_ID)
            .where(JOB.STATUS.`in`(ACTIVE))
            .doNothing()
            .returningResult(JOB.ID)
            .fetchOne()
            ?.value1()
    }

    /** The ID of the pending or running job of [type] for [entityId], or null when there is none. */
    fun activeJob(
        dsl: DSLContext,
        type: String,
        entityId: UUID,
    ): UUID? =
        dsl
            .select(JOB.ID)
            .from(JOB)
            .where(JOB.TYPE.eq(type), JOB.ENTITY_ID.eq(entityId), JOB.STATUS.`in`(ACTIVE))
            .fetchOne(JOB.ID)

    fun stats(dsl: DSLContext): QueueStats {
        fun count(status: JobStatus) = DSL.count().filterWhere(JOB.STATUS.eq(status))
        val row =
            dsl
                .select(count(JobStatus.PENDING), count(JobStatus.RUNNING), count(JobStatus.FAILED))
                .from(JOB)
                .fetchSingle()
        return QueueStats(depth = row.value1(), running = row.value2(), failed = row.value3())
    }

    /**
     * Marks failed (`LEASE_EXPIRED`) the running jobs of [types] whose lease expired on their last attempt (their
     * worker crashed), and returns them so the worker can run [JobHandler.onFailed].
     */
    internal fun failExpired(
        dsl: DSLContext,
        types: Collection<String>,
    ): List<Job> =
        dsl
            .update(JOB)
            .set(JOB.STATUS, JobStatus.FAILED)
            .set(JOB.ERROR_CODE, JobWorker.LEASE_EXPIRED)
            .setNull(JOB.LOCKED_BY)
            .setNull(JOB.LOCKED_UNTIL)
            .set(JOB.FINISHED_AT, DSL.currentOffsetDateTime())
            .where(JOB.TYPE.`in`(types))
            .and(leaseExpired())
            .and(JOB.ATTEMPTS.ge(JOB.MAX_ATTEMPTS))
            .returningResult(JOB.ID, JOB.TYPE, JOB.ENTITY_ID, JOB.ATTEMPTS)
            .fetch { Job(it.value1()!!, it.value2()!!, it.value3()!!, it.value4()!!) }

    /**
     * Claims the next due job of one of [types] for [workerId], leased for [lease]. Skips rows other workers have
     * locked, so two workers never claim the same job. Also takes over jobs whose lease expired (their worker
     * crashed) and that have attempts left; [failExpired] handles the ones that don't.
     */
    internal fun claim(
        dsl: DSLContext,
        types: Collection<String>,
        workerId: String,
        lease: Duration,
    ): Job? =
        dsl.transactionResult { config ->
            val tx = DSL.using(config)
            val expired = leaseExpired().and(JOB.ATTEMPTS.lt(JOB.MAX_ATTEMPTS))
            val next =
                tx
                    .select(JOB.ID)
                    .from(JOB)
                    .where(JOB.TYPE.`in`(types))
                    .and(
                        JOB.STATUS
                            .eq(JobStatus.PENDING)
                            .and(JOB.RUN_AT.le(DSL.currentOffsetDateTime()))
                            .or(expired),
                    ).orderBy(JOB.RUN_AT)
                    .limit(1)
                    .forUpdate()
                    .skipLocked()
                    .fetchOne(JOB.ID) ?: return@transactionResult null

            tx
                .update(JOB)
                .set(JOB.STATUS, JobStatus.RUNNING)
                .set(JOB.ATTEMPTS, JOB.ATTEMPTS.plus(1))
                .set(JOB.LOCKED_BY, workerId)
                .set(JOB.LOCKED_UNTIL, dbNowPlus(lease))
                .where(JOB.ID.eq(next))
                .returningResult(JOB.ID, JOB.TYPE, JOB.ENTITY_ID, JOB.ATTEMPTS)
                .fetchSingle { Job(it.value1()!!, it.value2()!!, it.value3()!!, it.value4()!!) }
        }

    /** Extends the lease of [jobIds] still held by [workerId]. */
    internal fun heartbeat(
        dsl: DSLContext,
        jobIds: Collection<UUID>,
        workerId: String,
        lease: Duration,
    ) {
        dsl
            .update(JOB)
            .set(JOB.LOCKED_UNTIL, dbNowPlus(lease))
            .where(JOB.ID.`in`(jobIds))
            .and(JOB.STATUS.eq(JobStatus.RUNNING))
            .and(JOB.LOCKED_BY.eq(workerId))
            .execute()
    }

    internal fun succeed(
        dsl: DSLContext,
        job: Job,
        workerId: String,
    ): Boolean =
        dsl
            .update(JOB)
            .set(JOB.STATUS, JobStatus.SUCCEEDED)
            .setNull(JOB.ERROR_CODE)
            .set(JOB.FINISHED_AT, DSL.currentOffsetDateTime())
            .unlock()
            .whereHeldBy(job, workerId)
            .execute() == 1

    /**
     * Schedules a retry after [backoff], or marks the job failed once it has used all its attempts. Returns the new
     * status (`pending` for a retry, `failed` when no attempts are left), or null when this worker no longer holds
     * the job.
     */
    internal fun fail(
        dsl: DSLContext,
        job: Job,
        workerId: String,
        errorCode: String,
        backoff: Duration,
    ): JobStatus? {
        val exhausted = JOB.ATTEMPTS.ge(JOB.MAX_ATTEMPTS)
        return dsl
            .update(JOB)
            .set(JOB.STATUS, DSL.`when`(exhausted, JobStatus.FAILED).otherwise(JobStatus.PENDING))
            .set(JOB.ERROR_CODE, errorCode)
            .set(JOB.RUN_AT, DSL.`when`(exhausted, JOB.RUN_AT).otherwise(dbNowPlus(backoff)))
            .set(JOB.FINISHED_AT, DSL.`when`(exhausted, DSL.currentOffsetDateTime()))
            .unlock()
            .whereHeldBy(job, workerId)
            .returningResult(JOB.STATUS)
            .fetchOne()
            ?.value1()
    }

    /** Returns an unfinished job to the queue to run again now, without counting the attempt (graceful shutdown). */
    internal fun release(
        dsl: DSLContext,
        job: Job,
        workerId: String,
    ): Boolean =
        dsl
            .update(JOB)
            .set(JOB.STATUS, JobStatus.PENDING)
            .set(JOB.ATTEMPTS, JOB.ATTEMPTS.minus(1))
            .set(JOB.RUN_AT, DSL.currentOffsetDateTime())
            .unlock()
            .whereHeldBy(job, workerId)
            .execute() == 1

    private fun leaseExpired() = JOB.STATUS.eq(JobStatus.RUNNING).and(JOB.LOCKED_UNTIL.lt(DSL.currentOffsetDateTime()))

    private fun org.jooq.UpdateSetMoreStep<*>.unlock() = setNull(JOB.LOCKED_BY).setNull(JOB.LOCKED_UNTIL)

    // Fencing: only the worker holding this attempt may finish it. A worker whose lease expired and was taken over
    // (or whose job was released) changes nothing.
    private fun org.jooq.UpdateSetMoreStep<*>.whereHeldBy(
        job: Job,
        workerId: String,
    ) = where(JOB.ID.eq(job.id))
        .and(JOB.STATUS.eq(JobStatus.RUNNING))
        .and(JOB.LOCKED_BY.eq(workerId))
        .and(JOB.ATTEMPTS.eq(job.attempt))
}
