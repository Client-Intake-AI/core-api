package com.clientintake.coreapi.jobs

/**
 * Runs one type of background job. Register a handler by making it a bean (`@Singleton`); the worker picks up every
 * [JobHandler] bean at startup.
 *
 * Delivery is at least once: a job can run again after a crash, a lost lease, or a shutdown that interrupted it.
 * Handlers must be idempotent. Throw [JobFailedException] with a machine code to report a known failure; any other
 * exception is recorded as `UNEXPECTED_ERROR`. Either way the job is retried with backoff until its attempts run out,
 * and then [onFailed] runs.
 */
interface JobHandler {
    /** lower_snake_case, e.g. `conflict_check`. Must match the type passed to [JobQueue.enqueue]. */
    val type: String

    fun handle(job: Job)

    /**
     * Runs once after the job has failed for good: its last attempt failed, or its worker died during the last
     * attempt (`LEASE_EXPIRED`). Use it to record the failure on the handler's own entity (e.g. a `failed` status).
     * It is not retried: an exception is logged by class name only and dropped. By the time it runs, another job of
     * the same type may have been queued for the entity, so check before overwriting a newer state.
     */
    fun onFailed(job: Job) {}
}

/**
 * A job failure with a machine-readable [code] (UPPER_SNAKE_CASE), stored on the job. The code is the only thing
 * kept: never put client data in it.
 */
class JobFailedException(
    val code: String,
    cause: Throwable? = null,
) : RuntimeException(code, cause) {
    init {
        require(code.matches(ERROR_CODE)) { "Job error codes must be UPPER_SNAKE_CASE" }
    }

    private companion object {
        val ERROR_CODE = Regex("^[A-Z][A-Z0-9_]*$")
    }
}
