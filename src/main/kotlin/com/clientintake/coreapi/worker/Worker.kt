package com.clientintake.coreapi.worker

import com.clientintake.coreapi.config.WORKER_REQUIRED_ENV
import com.clientintake.coreapi.config.exitIfEnvMissing
import io.micronaut.context.ApplicationContext
import org.slf4j.LoggerFactory

/**
 * Background worker entry point: same codebase and image as the API, but no HTTP server.
 * The job queue and job handlers arrive in PRI-14; for now it starts the context and waits.
 */
fun main() {
    exitIfEnvMissing(WORKER_REQUIRED_ENV)
    val context = ApplicationContext.run("worker")
    Runtime.getRuntime().addShutdownHook(Thread { context.close() })
    LoggerFactory.getLogger("worker").info("Worker started")
    Thread.currentThread().join()
}
