package com.clientintake.coreapi.jobs

import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration

class WorkerSettingsTest {
    private val settings = WorkerSettings(retryBaseDelay = Duration.ofSeconds(10), retryMaxDelay = Duration.ofMinutes(10))

    @ParameterizedTest(name = "attempt {0} waits {1}s")
    @CsvSource("1, 10", "2, 20", "3, 40", "4, 80", "6, 320", "7, 600", "50, 600")
    fun `retry delay doubles with each failed attempt up to the maximum`(
        attempt: Int,
        seconds: Long,
    ) {
        assertEquals(Duration.ofSeconds(seconds), settings.retryDelay(attempt))
    }

    @Test
    fun `concurrency must be positive`() {
        assertThrows<IllegalArgumentException> { WorkerSettings(concurrency = 0) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "timeout", "Jane Doe not found", "CODE-1"])
    fun `job error codes must be UPPER_SNAKE_CASE so free text cannot be stored`(code: String) {
        assertThrows<IllegalArgumentException> { JobFailedException(code) }
    }

    @Test
    fun `two handlers for the same job type are refused at startup`() {
        val handler =
            object : JobHandler {
                override val type = "conflict_check"

                override fun handle(job: Job) = Unit
            }
        val error =
            assertThrows<IllegalArgumentException> {
                JobWorker(DSL.using(SQLDialect.POSTGRES), JobQueue(), listOf(handler, handler), settings)
            }
        assertEquals("More than one job handler for type 'conflict_check'", error.message)
    }
}
