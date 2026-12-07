package com.clientintake.coreapi.jobs

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clientintake.coreapi.db.jooq.enums.JobStatus
import com.clientintake.coreapi.db.jooq.tables.records.JobRecord
import com.clientintake.coreapi.db.jooq.tables.references.JOB
import com.clientintake.coreapi.db.migrate
import com.clientintake.coreapi.support.assertSqlState
import com.clientintake.coreapi.support.postgresContainer
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** The job queue and worker against a real Postgres. Each test uses its own job type, so tests don't share jobs. */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JobQueueIntegrationTest {
    private val postgres = postgresContainer().apply { start() }
    private val dataSource =
        HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = postgres.jdbcUrl
                username = postgres.username
                password = postgres.password
                maximumPoolSize = 20
            },
        ).also { ds -> ds.connection.use { migrate(it) } }
    private val dsl = DSL.using(dataSource, SQLDialect.POSTGRES)
    private val queue = JobQueue()
    private val workers = mutableListOf<JobWorker>()

    private val fast =
        WorkerSettings(
            concurrency = 4,
            pollInterval = Duration.ofMillis(20),
            lease = Duration.ofSeconds(10),
            shutdownTimeout = Duration.ofSeconds(5),
            retryBaseDelay = Duration.ofMillis(100),
            retryMaxDelay = Duration.ofSeconds(1),
        )

    @AfterEach
    fun stopWorkers() {
        workers.forEach { it.stop() }
        workers.clear()
    }

    @AfterAll
    fun stop() {
        dataSource.close()
        postgres.stop()
    }

    private fun uniqueType() = "test_" + UUID.randomUUID().toString().replace("-", "_")

    private fun handler(
        type: String,
        onFailed: (Job) -> Unit = {},
        block: (Job) -> Unit,
    ) = object : JobHandler {
        override val type = type

        override fun handle(job: Job) = block(job)

        override fun onFailed(job: Job) = onFailed(job)
    }

    private fun startWorker(
        vararg handlers: JobHandler,
        settings: WorkerSettings = fast,
    ) = JobWorker(dsl, queue, handlers.toList(), settings).also {
        workers += it
        it.start()
    }

    private fun enqueue(
        type: String,
        entityId: UUID = UUID.randomUUID(),
        maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    ): UUID = queue.enqueue(dsl, type, entityId, maxAttempts) ?: error("job was not enqueued")

    private fun job(id: UUID): JobRecord = dsl.selectFrom(JOB).where(JOB.ID.eq(id)).fetchSingle()

    private fun awaitStatus(
        id: UUID,
        status: JobStatus,
    ): JobRecord {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (System.nanoTime() < deadline) {
            job(id).takeIf { it.status == status }?.let { return it }
            Thread.sleep(20)
        }
        throw AssertionError("Job $id did not reach $status; it is ${job(id).status}")
    }

    @Test
    fun `an enqueued job is picked up and run by its registered handler`() {
        val type = uniqueType()
        val entityId = UUID.randomUUID()
        val seen = Collections.synchronizedList(mutableListOf<Job>())
        val id = enqueue(type, entityId)

        startWorker(handler(type) { seen += it })

        val done = awaitStatus(id, JobStatus.SUCCEEDED)
        assertEquals(listOf(Job(id, type, entityId, attempt = 1)), seen)
        assertEquals(1, done.attempts)
        assertNotNull(done.finishedAt)
        assertNull(done.lockedBy)
        assertNull(done.errorCode)
    }

    @Test
    fun `a worker leaves jobs of types it has no handler for in the queue`() {
        val unhandled = enqueue(uniqueType())
        val type = uniqueType()
        val handled = enqueue(type)

        startWorker(handler(type) {})

        awaitStatus(handled, JobStatus.SUCCEEDED)
        assertEquals(JobStatus.PENDING, job(unhandled).status)
    }

    @Test
    fun `a failing job is retried with backoff, then marked failed with its error code`() {
        val type = uniqueType()
        val startedAt = Collections.synchronizedList(mutableListOf<Long>())
        val id = enqueue(type, maxAttempts = 3)

        startWorker(
            handler(type) {
                startedAt += System.nanoTime()
                throw JobFailedException("UPSTREAM_UNAVAILABLE")
            },
        )

        val failed = awaitStatus(id, JobStatus.FAILED)
        assertEquals(3, failed.attempts)
        assertEquals("UPSTREAM_UNAVAILABLE", failed.errorCode)
        assertNotNull(failed.finishedAt)
        Thread.sleep(300) // No further attempt after the job is failed.
        assertEquals(3, startedAt.size)
        val gapsMs = startedAt.zipWithNext { a, b -> TimeUnit.NANOSECONDS.toMillis(b - a) }
        assertTrue(gapsMs[0] >= 100, "first retry after ${gapsMs[0]}ms, expected at least 100ms")
        assertTrue(gapsMs[1] >= 200, "second retry after ${gapsMs[1]}ms, expected at least 200ms (doubled)")
    }

    @Test
    fun `a job waiting for a retry is pending, with its error code and a later run time`() {
        val type = uniqueType()
        val attempted = CountDownLatch(1)
        val id = enqueue(type)

        startWorker(
            handler(type) {
                attempted.countDown()
                throw JobFailedException("UPSTREAM_UNAVAILABLE")
            },
            settings = fast.copy(retryBaseDelay = Duration.ofMinutes(5), retryMaxDelay = Duration.ofMinutes(5)),
        )

        assertTrue(attempted.await(10, TimeUnit.SECONDS))
        val waiting = awaitStatus(id, JobStatus.PENDING)
        assertEquals(1, waiting.attempts)
        assertEquals("UPSTREAM_UNAVAILABLE", waiting.errorCode)
        assertTrue(waiting.runAt!!.isAfter(waiting.createdAt!!.plusMinutes(4)), "run_at ${waiting.runAt}")
    }

    @Test
    fun `an unexpected exception is stored as UNEXPECTED_ERROR and its message is never logged`() {
        val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        root.addAppender(appender)
        try {
            val type = uniqueType()
            val id = enqueue(type, maxAttempts = 1)

            startWorker(handler(type) { throw IllegalStateException("Jane Client, jane@example.com") })

            assertEquals(JobWorker.UNEXPECTED_ERROR, awaitStatus(id, JobStatus.FAILED).errorCode)
            assertTrue(appender.list.any { it.formattedMessage.contains(id.toString()) })
            appender.list.forEach { event ->
                val text = "${event.formattedMessage} ${event.throwableProxy?.message}"
                assertFalse(text.contains("Jane") || text.contains("jane@"), "Client data in log: $text")
            }
        } finally {
            root.detachAppender(appender)
        }
    }

    @Test
    fun `a job enqueued in a rolled-back transaction never runs`() {
        val type = uniqueType()
        val rolledBackEntity = UUID.randomUUID()
        val ran = Collections.synchronizedList(mutableListOf<UUID>())

        assertThrows<IllegalStateException> {
            dsl.transaction { config ->
                queue.enqueue(DSL.using(config), type, rolledBackEntity)
                throw IllegalStateException("the triggering write failed")
            }
        }
        val committed = enqueue(type)
        startWorker(handler(type) { ran += it.entityId })

        awaitStatus(committed, JobStatus.SUCCEEDED)
        assertEquals(0, dsl.fetchCount(JOB, JOB.ENTITY_ID.eq(rolledBackEntity)))
        assertFalse(rolledBackEntity in ran)
    }

    @Test
    fun `a job enqueued in a committed transaction is stored with the triggering write`() {
        val type = uniqueType()
        val entityId = UUID.randomUUID()

        dsl.transaction { config -> queue.enqueue(DSL.using(config), type, entityId) }

        assertEquals(1, dsl.fetchCount(JOB, JOB.ENTITY_ID.eq(entityId).and(JOB.STATUS.eq(JobStatus.PENDING))))
    }

    @Test
    fun `two workers never run the same job at the same time`() {
        val type = uniqueType()
        val running = ConcurrentHashMap.newKeySet<UUID>()
        val runs = ConcurrentHashMap<UUID, AtomicInteger>()
        val overlaps = AtomicInteger()
        val ids = (1..40).map { enqueue(type) }
        val slowHandler =
            handler(type) { job ->
                if (!running.add(job.id)) overlaps.incrementAndGet()
                runs.computeIfAbsent(job.id) { AtomicInteger() }.incrementAndGet()
                Thread.sleep(10)
                running.remove(job.id)
            }

        startWorker(slowHandler)
        startWorker(slowHandler)

        ids.forEach { awaitStatus(it, JobStatus.SUCCEEDED) }
        assertEquals(0, overlaps.get())
        assertEquals(ids.toSet(), runs.keys)
        assertTrue(runs.values.all { it.get() == 1 }, "runs per job: $runs")
    }

    @Test
    fun `a job that outlives its initial lease is kept by heartbeats and not run by a second worker`() {
        val type = uniqueType()
        val runs = AtomicInteger()
        val id = enqueue(type)
        val shortLease = fast.copy(lease = Duration.ofMillis(300))
        val slowHandler =
            handler(type) {
                runs.incrementAndGet()
                Thread.sleep(1_200)
            }

        startWorker(slowHandler, settings = shortLease)
        startWorker(slowHandler, settings = shortLease)

        awaitStatus(id, JobStatus.SUCCEEDED)
        assertEquals(1, runs.get())
    }

    @Test
    fun `a job left running by a crashed worker is taken over once its lease expires`() {
        val type = uniqueType()
        val id = insertAbandonedJob(type, attempts = 1, maxAttempts = 3)

        startWorker(handler(type) {})

        assertEquals(2, awaitStatus(id, JobStatus.SUCCEEDED).attempts)
    }

    @Test
    fun `a job left running by a crashed worker on its last attempt is marked failed`() {
        val type = uniqueType()
        val ran = AtomicBoolean(false)
        val id = insertAbandonedJob(type, attempts = 3, maxAttempts = 3)

        startWorker(handler(type) { ran.set(true) })

        assertEquals("LEASE_EXPIRED", awaitStatus(id, JobStatus.FAILED).errorCode)
        assertFalse(ran.get())
    }

    @Test
    fun `onFailed runs once, after the last attempt fails, and not on retries`() {
        val type = uniqueType()
        val attempts = AtomicInteger()
        val failed = Collections.synchronizedList(mutableListOf<Job>())
        val id = enqueue(type, maxAttempts = 3)

        startWorker(
            handler(type, onFailed = { failed += it }) {
                attempts.incrementAndGet()
                throw JobFailedException("ALWAYS")
            },
        )

        awaitStatus(id, JobStatus.FAILED)
        awaitCondition { failed.isNotEmpty() }
        Thread.sleep(200)
        assertEquals(3, attempts.get())
        assertEquals(listOf(id to 3), failed.map { it.id to it.attempt })
    }

    @Test
    fun `onFailed doesn't run for a job that fails and then succeeds`() {
        val type = uniqueType()
        val attempts = AtomicInteger()
        val failed = AtomicBoolean(false)
        val id = enqueue(type, maxAttempts = 3)

        startWorker(
            handler(type, onFailed = { failed.set(true) }) {
                if (attempts.incrementAndGet() ==
                    1
                ) {
                    throw JobFailedException("ONCE")
                }
            },
        )

        awaitStatus(id, JobStatus.SUCCEEDED)
        assertFalse(failed.get())
    }

    @Test
    fun `onFailed runs for a job whose worker crashed on its last attempt`() {
        val type = uniqueType()
        val failed = Collections.synchronizedList(mutableListOf<UUID>())
        val id = insertAbandonedJob(type, attempts = 3, maxAttempts = 3)

        startWorker(handler(type, onFailed = { failed += it.id }) {})

        awaitStatus(id, JobStatus.FAILED)
        awaitCondition { failed.isNotEmpty() }
        assertEquals(listOf(id), failed)
    }

    @Test
    fun `an exception from onFailed is logged by class only and leaves the job failed`() {
        val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        root.addAppender(appender)
        try {
            val type = uniqueType()
            val id = enqueue(type, maxAttempts = 1)

            startWorker(
                handler(type, onFailed = { throw IllegalStateException("Jane Client") }) { throw JobFailedException("ALWAYS") },
            )

            assertEquals("ALWAYS", awaitStatus(id, JobStatus.FAILED).errorCode)
            awaitCondition { appender.list.any { it.formattedMessage.contains("onFailed threw") } }
            assertFalse(appender.list.any { it.formattedMessage.contains("Jane") })
        } finally {
            root.detachAppender(appender)
        }
    }

    @Test
    fun `activeJob finds the pending or running job of a type for an entity, and none once it finished`() {
        val type = uniqueType()
        val entityId = UUID.randomUUID()
        val id = enqueue(type, entityId)
        assertEquals(id, queue.activeJob(dsl, type, entityId))
        assertNull(queue.activeJob(dsl, uniqueType(), entityId))

        startWorker(handler(type) {})

        awaitStatus(id, JobStatus.SUCCEEDED)
        assertNull(queue.activeJob(dsl, type, entityId))
    }

    @Test
    fun `a duplicate enqueue for the same type and entity while one is pending or running is a no-op`() {
        val type = uniqueType()
        val entityId = UUID.randomUUID()
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val first = enqueue(type, entityId)

        assertNull(queue.enqueue(dsl, type, entityId))
        assertEquals(1, dsl.fetchCount(JOB, JOB.ENTITY_ID.eq(entityId)))

        startWorker(
            handler(type) {
                started.countDown()
                release.await()
            },
        )
        assertTrue(started.await(10, TimeUnit.SECONDS))
        assertNull(queue.enqueue(dsl, type, entityId))
        release.countDown()
        awaitStatus(first, JobStatus.SUCCEEDED)

        assertNotNull(queue.enqueue(dsl, type, entityId), "a finished job doesn't block a new one")
        assertNotNull(queue.enqueue(dsl, uniqueType(), entityId), "another job type for the same entity is separate")
    }

    @Test
    fun `on shutdown the worker lets in-flight jobs finish`() {
        val type = uniqueType()
        val started = CountDownLatch(1)
        val id = enqueue(type)
        val worker =
            startWorker(
                handler(type) {
                    started.countDown()
                    Thread.sleep(300)
                },
            )
        assertTrue(started.await(10, TimeUnit.SECONDS))

        worker.stop()

        assertEquals(JobStatus.SUCCEEDED, job(id).status)
    }

    @Test
    fun `on shutdown a job that outlasts the timeout is released back to the queue without using an attempt`() {
        val type = uniqueType()
        val started = CountDownLatch(1)
        val interrupted = AtomicBoolean(false)
        val id = enqueue(type)
        val worker =
            startWorker(
                handler(type) {
                    started.countDown()
                    try {
                        Thread.sleep(30_000)
                    } catch (e: InterruptedException) {
                        interrupted.set(true)
                        throw e
                    }
                },
                settings = fast.copy(shutdownTimeout = Duration.ofMillis(200)),
            )
        assertTrue(started.await(10, TimeUnit.SECONDS))

        worker.stop()

        val released = job(id)
        assertEquals(JobStatus.PENDING, released.status)
        assertEquals(0, released.attempts)
        assertNull(released.lockedBy)
        assertNull(released.errorCode, "the interrupted handler's failure was not recorded")
        assertTrue(interrupted.get())

        startWorker(handler(type) {})
        assertEquals(1, awaitStatus(id, JobStatus.SUCCEEDED).attempts)
    }

    @Test
    fun `queue depth and failed count can be read`() {
        val before = queue.stats(dsl)
        val type = uniqueType()
        enqueue(uniqueType())
        enqueue(uniqueType())
        val failing = enqueue(type, maxAttempts = 1)
        startWorker(handler(type) { throw JobFailedException("BROKEN") })
        awaitStatus(failing, JobStatus.FAILED)
        stopWorkers()

        val after = queue.stats(dsl)

        assertEquals(QueueStats(depth = before.depth + 2, running = before.running, failed = before.failed + 1), after)
    }

    @Test
    fun `job types and error codes in the table are machine codes only`() {
        assertThrows<IllegalArgumentException> { queue.enqueue(dsl, "Conflict Check", UUID.randomUUID()) }
        assertSqlState("23514") {
            dsl.execute("INSERT INTO job (type, entity_id, max_attempts) VALUES ('Jane Doe', gen_random_uuid(), 1)")
        }
        assertSqlState("23514") {
            dsl.execute(
                "INSERT INTO job (type, entity_id, max_attempts, error_code) VALUES ('x', gen_random_uuid(), 1, 'jane@example.com')",
            )
        }
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("Condition not met in time")
            Thread.sleep(20)
        }
    }

    private fun insertAbandonedJob(
        type: String,
        attempts: Int,
        maxAttempts: Int,
    ): UUID =
        dsl
            .insertInto(JOB)
            .set(JOB.TYPE, type)
            .set(JOB.ENTITY_ID, UUID.randomUUID())
            .set(JOB.STATUS, JobStatus.RUNNING)
            .set(JOB.ATTEMPTS, attempts)
            .set(JOB.MAX_ATTEMPTS, maxAttempts)
            .set(JOB.LOCKED_BY, "worker-crashed")
            .set(JOB.LOCKED_UNTIL, DSL.field("now() - interval '1 second'", JOB.LOCKED_UNTIL.dataType))
            .returningResult(JOB.ID)
            .fetchSingle()
            .value1()!!
}
