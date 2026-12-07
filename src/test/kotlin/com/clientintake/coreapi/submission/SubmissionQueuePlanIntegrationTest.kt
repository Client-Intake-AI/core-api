package com.clientintake.coreapi.submission

import com.clientintake.coreapi.db.jooq.enums.ConflictStatus
import com.clientintake.coreapi.db.jooq.enums.MatterType
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import com.clientintake.coreapi.db.migrate
import com.clientintake.coreapi.support.Fixtures
import com.clientintake.coreapi.support.connect
import com.clientintake.coreapi.support.postgresContainer
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.sql.Connection
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The queue query reads through the submission indexes, not a sequential scan (PRI-20). The table is filled with
 * several firms' submissions and analyzed, so the planner chooses as it would in production.
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SubmissionQueuePlanIntegrationTest {
    private val postgres = postgresContainer()
    private lateinit var connection: Connection
    private lateinit var dsl: DSLContext
    private lateinit var firm: UUID

    @BeforeAll
    fun start() {
        postgres.start()
        connection = postgres.connect()
        migrate(connection)
        dsl = DSL.using(connection, SQLDialect.POSTGRES)
        val fixtures = Fixtures(dsl)
        val firms = List(20) { fixtures.firm() }
        firm = firms.first()
        // 2,000 submissions per firm, spread over statuses, conflict statuses, matter types, and time.
        connection.createStatement().use {
            it.execute(
                """
                INSERT INTO submission (firm_id, matter_type, client_name, client_email, answers, answers_schema_version,
                                        disclaimer_acknowledged_at, status, decline_reason, conflict_status, created_at)
                SELECT f.id,
                       (enum_range(NULL::matter_type))[1 + n % 2],
                       'Synthetic', 'synthetic@example.test', '{}', '1', now(),
                       (enum_range(NULL::submission_status))[1 + n % 6],
                       NULL,
                       (enum_range(NULL::conflict_status))[1 + n % 5],
                       now() - n * interval '1 minute'
                FROM firm f, generate_series(1, 2000) n
                """.trimIndent(),
            )
            it.execute("ANALYZE submission")
        }
    }

    @AfterAll
    fun stop() {
        connection.close()
        postgres.stop()
    }

    fun queries() =
        listOf(
            SubmissionListQuery(),
            SubmissionListQuery(after = QueueCursor(OffsetDateTime.now().minusDays(1), UUID.randomUUID())),
            SubmissionListQuery(status = SubmissionStatus.CONFLICT_REVIEW),
            SubmissionListQuery(status = SubmissionStatus.CONFLICT_REVIEW, conflictStatus = ConflictStatus.REVIEW_NEEDED),
            SubmissionListQuery(conflictStatus = ConflictStatus.FAILED, matterType = MatterType.PI_SLIP_AND_FALL),
            SubmissionListQuery(assignedTo = UUID.randomUUID()),
        )

    @ParameterizedTest
    @MethodSource("queries")
    fun `the list query uses a submission queue index, never a sequential scan`(query: SubmissionListQuery) {
        val plan = dsl.explain(listQuery(dsl, firm, query)).plan()

        assertFalse(plan.contains("Seq Scan on submission"), plan)
        assertTrue(plan.contains("submission_firm_created_idx") || plan.contains("submission_queue_idx"), plan)
    }
}
