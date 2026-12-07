package com.clientintake.coreapi.worker

import com.clientintake.coreapi.config.WORKER_REQUIRED_ENV
import com.clientintake.coreapi.config.exitIfEnvMissing
import com.clientintake.coreapi.jobs.JobWorker
import io.micronaut.context.ApplicationContext

/**
 * Background worker entry point: same codebase and image as the API, but no HTTP server. Runs queued jobs
 * (PRI-14) until the process is stopped; closing the context lets in-flight jobs finish or releases them.
 */
fun main() {
    exitIfEnvMissing(WORKER_REQUIRED_ENV)
    val context = ApplicationContext.run("worker")
    Runtime.getRuntime().addShutdownHook(Thread { context.close() })
    context.getBean(JobWorker::class.java).start()
    Thread.currentThread().join()
}
