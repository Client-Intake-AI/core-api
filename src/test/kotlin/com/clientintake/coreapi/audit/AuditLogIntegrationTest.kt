package com.clientintake.coreapi.audit

import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.db.migrate
import com.clientintake.coreapi.support.Fixtures
import com.clientintake.coreapi.support.assertSqlState
import com.clientintake.coreapi.support.connect
import com.clientintake.coreapi.support.postgresContainer
import com.clientintake.coreapi.support.queryColumn
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID

/** Postgres error codes: 42501 insufficient privilege (append-only trigger), 23514 check constraint. */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AuditLogIntegrationTest {
    private val postgres = postgresContainer().apply { start() }
    private val connection = postgres.connect().also { migrate(it) }
    private val dsl = DSL.using(connection, SQLDialect.POSTGRES)
    private val fixtures = Fixtures(dsl)
    private val audit = AuditLog()

    @AfterAll
    fun stop() {
        connection.close()
        postgres.stop()
    }

    private inner class Scenario {
        val firm = fixtures.firm()
        val lawyer = fixtures.lawyer(firm)
        val submission = fixtures.submission(firm)
        val actor = AuditActor(firm, lawyer)

        fun eventCount() = countEvents(submission)
    }

    @Test
    fun `record writes exactly one row with the given actor, action, entity, and metadata`() {
        val s = Scenario()
        val id =
            audit.record(
                dsl,
                s.actor,
                AuditAction.SUBMISSION_ACCEPTED,
                AuditEntity.SUBMISSION,
                s.submission,
                mapOf("fromStatus" to SubmissionStatus.TRIAGE, "toStatus" to SubmissionStatus.CONFLICT_REVIEW),
            )

        val events = audit.eventsFor(dsl, s.firm, AuditEntity.SUBMISSION, s.submission)
        assertEquals(1, s.eventCount())
        assertEquals(1, events.size)
        with(events.single()) {
            assertEquals(id, this.id)
            assertEquals(s.firm, firmId)
            assertEquals(s.lawyer, actorId)
            assertEquals(AuditAction.SUBMISSION_ACCEPTED, action)
            assertEquals(AuditEntity.SUBMISSION, entity)
            assertEquals(s.submission, entityId)
            assertEquals("""{"toStatus": "conflict_review", "fromStatus": "triage"}""", metadata.data())
        }
    }

    @Test
    fun `metadata IDs and counts are stored as JSON strings and numbers, and system actions have no actor`() {
        val s = Scenario()
        val importId = UUID.randomUUID()
        audit.record(
            dsl,
            AuditActor(s.firm, userId = null),
            AuditAction.CONFLICT_IMPORT_COMMITTED,
            AuditEntity.CONFLICT_IMPORT,
            importId,
            mapOf("rowsAdded" to 3, "rowsFailed" to 0L),
        )

        val event = audit.eventsFor(dsl, s.firm, AuditEntity.CONFLICT_IMPORT, importId).single()
        assertEquals(null, event.actorId)
        assertEquals("""{"rowsAdded": 3, "rowsFailed": 0}""", event.metadata.data())

        val draftId = UUID.randomUUID()
        audit.record(dsl, s.actor, AuditAction.DRAFT_REQUESTED, AuditEntity.SUBMISSION, s.submission, mapOf("draftId" to draftId))
        val draftEvent = audit.eventsFor(dsl, s.firm, AuditEntity.SUBMISSION, s.submission).single()
        assertEquals("""{"draftId": "$draftId"}""", draftEvent.metadata.data())
    }

    @Test
    fun `an event commits together with the change it records`() {
        val s = Scenario()
        dsl.transaction { config ->
            val tx = DSL.using(config)
            tx
                .update(SUBMISSION)
                .set(SUBMISSION.ASSIGNED_TO, s.lawyer)
                .where(SUBMISSION.ID.eq(s.submission))
                .execute()
            audit.record(tx, s.actor, AuditAction.SUBMISSION_ASSIGNED, AuditEntity.SUBMISSION, s.submission)
        }

        assertEquals(1, s.eventCount())
    }

    @Test
    fun `no event is written when the caller's transaction rolls back`() {
        val s = Scenario()
        assertThrows<IllegalStateException> {
            dsl.transaction { config ->
                val tx = DSL.using(config)
                tx
                    .update(SUBMISSION)
                    .set(SUBMISSION.ASSIGNED_TO, s.lawyer)
                    .where(SUBMISSION.ID.eq(s.submission))
                    .execute()
                audit.record(tx, s.actor, AuditAction.SUBMISSION_ASSIGNED, AuditEntity.SUBMISSION, s.submission)
                throw IllegalStateException("the change failed after the event was recorded")
            }
        }

        assertEquals(0, s.eventCount())
        assertEquals(
            listOf(null),
            connection.queryColumn("SELECT assigned_to FROM submission WHERE id = '${s.submission}'"),
        )
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(
        strings = [
            "UPDATE audit_log SET action = 'submission_declined' WHERE entity_id = '%s'",
            "UPDATE audit_log SET metadata = '{}' WHERE entity_id = '%s'",
            "DELETE FROM audit_log WHERE entity_id = '%s'",
            "TRUNCATE audit_log",
        ],
    )
    fun `the database rejects changing or removing audit events, even with raw SQL from the app's user`(sql: String) {
        val s = Scenario()
        audit.record(dsl, s.actor, AuditAction.SUBMISSION_ASSIGNED, AuditEntity.SUBMISSION, s.submission)

        assertSqlState("42501") { execute(sql.format(s.submission)) }
        assertEquals(1, s.eventCount())
    }

    @Test
    fun `every audit action is accepted by the database`() {
        val s = Scenario()
        AuditAction.entries.forEach { action ->
            audit.record(dsl, s.actor, action, AuditEntity.SUBMISSION, s.submission)
        }

        assertEquals(AuditAction.entries, audit.eventsFor(dsl, s.firm, AuditEntity.SUBMISSION, s.submission).map { it.action })
    }

    @Test
    fun `unknown actions are rejected by the database`() {
        val s = Scenario()

        assertSqlState("23514") {
            execute(
                "INSERT INTO audit_log (firm_id, actor_id, action, entity, entity_id) " +
                    "VALUES ('${s.firm}', '${s.lawyer}', 'submission_viewed', 'submission', '${s.submission}')",
            )
        }
        assertEquals(0, s.eventCount())
    }

    @Test
    fun `metadata keys outside the allowlist are rejected and nothing is written`() {
        val s = Scenario()

        assertThrows<IllegalArgumentException> {
            audit.record(
                dsl,
                s.actor,
                AuditAction.SUBMISSION_ASSIGNED,
                AuditEntity.SUBMISSION,
                s.submission,
                mapOf("clientEmail" to UUID.randomUUID()),
            )
        }
        assertEquals(0, s.eventCount())
    }

    @Test
    fun `events are listed only for the requested firm`() {
        val s = Scenario()
        val otherFirm = fixtures.firm()
        audit.record(dsl, s.actor, AuditAction.SUBMISSION_ASSIGNED, AuditEntity.SUBMISSION, s.submission)

        assertEquals(emptyList<AuditEvent>(), audit.eventsFor(dsl, otherFirm, AuditEntity.SUBMISSION, s.submission))
    }

    private fun countEvents(entityId: UUID): Int =
        (connection.queryColumn("SELECT count(*) FROM audit_log WHERE entity_id = '$entityId'").single() as Long).toInt()

    private fun execute(sql: String) {
        connection.createStatement().use { it.execute(sql) }
    }
}
