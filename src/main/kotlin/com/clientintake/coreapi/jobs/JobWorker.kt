package com.clientintake.coreapi.jobs

import com.clientintake.coreapi.db.jooq.enums.JobStatus
import io.micronaut.context.annotation.Factory
import io.micronaut.context.annotation.Value
import jakarta.annotation.PreDestroy
import jakarta.inject.Singleton
import org.jooq.DSLContext
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class WorkerSettings(
    /** Jobs run at the same time by one worker process. */
    val concurrency: Int = 4,
    /** How long to wait before polling again when no job is due. */
    val pollInterval: Duration = Duration.ofSeconds(1),
    /** How long a claimed job stays locked without a heartbeat. The worker renews it every third of this. */
    val lease: Duration = Duration.ofMinutes(2),
    /** How long shutdown waits for in-flight jobs before releasing them back to the queue. */
    val shutdownTimeout: Duration = Duration.ofSeconds(30),
    /** Delay before the first retry; doubles with each failed attempt, up to [retryMaxDelay]. */
    val retryBaseDelay: Duration = Duration.ofSeconds(10),
    val retryMaxDelay: Duration = Duration.ofMinutes(10),
) {
    init {
        require(concurrency > 0) { "worker concurrency must be positive" }
    }

    /** Delay before retrying after failed attempt number [attempt] (1-based). */
    fun retryDelay(attempt: Int): Duration {
        val doublings = (attempt - 1).coerceIn(0, 30)
        val delay = retryBaseDelay.multipliedBy(1L shl doublings)
        return if (delay > retryMaxDelay) retryMaxDelay else delay
    }
}

@Factory
class WorkerSettingsFactory {
    @Singleton
    fun workerSettings(
        @Value("\${worker.concurrency:4}") concurrency: Int,
    ) = WorkerSettings(concurrency = concurrency)
}

/**
 * Polls the job queue and runs each job with its registered [JobHandler] (PRI-14). Started only by the `worker`
 * entry point; [stop] runs when the application context closes: it stops claiming, waits up to
 * [WorkerSettings.shutdownTimeout] for in-flight jobs, then releases any still running back to the queue.
 *
 * Logs carry job IDs, types, attempts, and error codes only (CLAUDE.md rule 1).
 */
@Singleton
class JobWorker(
    private val dsl: DSLContext,
    private val queue: JobQueue,
    handlers: List<JobHandler>,
    private val settings: WorkerSettings,
) {
    private val log = LoggerFactory.getLogger(JobWorker::class.java)
    private val registry: Map<String, JobHandler> =
        handlers.groupBy { it.type }.mapValues { (type, sameType) ->
            require(sameType.size == 1) { "More than one job handler for type '$type'" }
            sameType.single()
        }

    /** Identifies this process in `job.locked_by`. */
    val workerId = "worker-${UUID.randomUUID()}"

    private val inFlight = ConcurrentHashMap<UUID, Job>()
    private val slots = Semaphore(settings.concurrency)
    private val executor =
        Executors.newFixedThreadPool(
            settings.concurrency,
            Thread
                .ofPlatform()
                .daemon()
                .name("job-runner-", 1)
                .factory(),
        )
    private val heartbeat =
        Executors.newSingleThreadScheduledExecutor(
            Thread
                .ofPlatform()
                .daemon()
                .name("job-heartbeat")
                .factory(),
        )
    private val poller =
        Thread
            .ofPlatform()
            .daemon()
            .name("job-poller")
            .unstarted(::poll)
    private val started = AtomicBoolean(false)

    @Volatile
    private var stopping = false

    fun start() {
        check(started.compareAndSet(false, true)) { "Worker already started" }
        val renewEvery = settings.lease.toMillis() / 3
        heartbeat.scheduleAtFixedRate(::renewLeases, renewEvery, renewEvery, TimeUnit.MILLISECONDS)
        poller.start()
        log.info("Job worker {} started: concurrency {}, job types {}", workerId, settings.concurrency, registry.keys.sorted())
    }

    @PreDestroy
    fun stop() {
        if (!started.get() || stopping) return
        stopping = true
        poller.interrupt()
        poller.join()
        executor.shutdown()
        if (!executor.awaitTermination(settings.shutdownTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
            // Release before interrupting: a handler that finishes after this point can no longer record a result.
            inFlight.values.forEach { job ->
                runCatching { queue.release(dsl, job, workerId) }
                    .onSuccess { released -> if (released) log.info("Job {} ({}) released on shutdown", job.id, job.type) }
                    .onFailure { log.warn("Could not release job {}: {}", job.id, it.javaClass.simpleName) }
            }
            executor.shutdownNow()
            executor.awaitTermination(settings.shutdownTimeout.toMillis(), TimeUnit.MILLISECONDS)
        }
        heartbeat.shutdownNow()
        log.info("Job worker {} stopped", workerId)
    }

    private fun poll() {
        while (!stopping) {
            try {
                slots.acquire()
                val job = claimNext()
                if (job == null) {
                    slots.release()
                    Thread.sleep(settings.pollInterval)
                    continue
                }
                inFlight[job.id] = job
                executor.execute {
                    try {
                        run(job)
                    } finally {
                        inFlight.remove(job.id)
                        slots.release()
                    }
                }
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun claimNext(): Job? {
        if (registry.isEmpty()) return null
        return try {
            queue.failExpired(dsl, registry.keys).forEach { job ->
                log.warn("Job {} ({}) failed attempt {}: {}", job.id, job.type, job.attempt, LEASE_EXPIRED)
                notifyFailed(job)
            }
            queue.claim(dsl, registry.keys, workerId, settings.lease)
        } catch (e: Exception) {
            if (!stopping) log.warn("Could not claim a job: {}", e.javaClass.simpleName)
            null
        }
    }

    private fun run(job: Job) {
        val errorCode =
            try {
                registry.getValue(job.type).handle(job)
                null
            } catch (e: JobFailedException) {
                e.code
            } catch (e: Exception) {
                // The exception's message can hold client data, so only its class is logged.
                log.warn("Job {} ({}) threw {}", job.id, job.type, e.javaClass.name)
                UNEXPECTED_ERROR
            }
        try {
            val status =
                if (errorCode == null) {
                    JobStatus.SUCCEEDED.takeIf { queue.succeed(dsl, job, workerId) }
                } else {
                    queue.fail(dsl, job, workerId, errorCode, settings.retryDelay(job.attempt))
                }
            when {
                status == null -> log.warn("Job {} ({}) result discarded: no longer held by this worker", job.id, job.type)
                errorCode == null -> log.info("Job {} ({}) succeeded on attempt {}", job.id, job.type, job.attempt)
                else -> log.warn("Job {} ({}) failed attempt {}: {}", job.id, job.type, job.attempt, errorCode)
            }
            if (status == JobStatus.FAILED) notifyFailed(job)
        } catch (e: Exception) {
            // The lease expires and another worker retries the job.
            log.warn("Could not record the result of job {}: {}", job.id, e.javaClass.simpleName)
        }
    }

    private fun notifyFailed(job: Job) {
        try {
            registry.getValue(job.type).onFailed(job)
        } catch (e: Exception) {
            log.warn("Job {} ({}) onFailed threw {}", job.id, job.type, e.javaClass.name)
        }
    }

    private fun renewLeases() {
        val ids = inFlight.keys.toList()
        if (ids.isEmpty()) return
        try {
            queue.heartbeat(dsl, ids, workerId, settings.lease)
        } catch (e: Exception) {
            log.warn("Could not renew job leases: {}", e.javaClass.simpleName)
        }
    }

    companion object {
        const val UNEXPECTED_ERROR = "UNEXPECTED_ERROR"
        const val LEASE_EXPIRED = "LEASE_EXPIRED"
    }
}
