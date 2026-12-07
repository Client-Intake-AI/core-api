package com.clientintake.coreapi.submission

import com.clientintake.coreapi.audit.AuditActor
import com.clientintake.coreapi.audit.AuditEntity
import com.clientintake.coreapi.audit.AuditLog
import com.clientintake.coreapi.db.jooq.enums.DeclineReason
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import com.clientintake.coreapi.db.jooq.tables.references.APP_USER
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.db.migrate
import com.clientintake.coreapi.error.ApiException
import com.clientintake.coreapi.support.Fixtures
import com.clientintake.coreapi.support.connect
import com.clientintake.coreapi.support.postgresContainer
import io.micronaut.http.HttpStatus
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SubmissionStateMachineIntegrationTest {
    private val postgres = postgresContainer().apply { start() }
    private val connection = postgres.connect().also { migrate(it) }
    private val dsl = DSL.using(connection, SQLDialect.POSTGRES)
    private val fixtures = Fixtures(dsl)
    private val auditLog = AuditLog()
    private val machine = SubmissionStateMachine(auditLog)

    @AfterAll
    fun stop() {
        connection.close()
        postgres.stop()
    }

    private inner class Scenario(
        status: SubmissionStatus = SubmissionStatus.NEW,
    ) {
        val firm = fixtures.firm()
        val user = fixtures.staff(firm)
        val actor = AuditActor(firm, user)
        val submission = fixtures.submission(firm, status)

        fun status() =
            dsl
                .select(SUBMISSION.STATUS)
                .from(SUBMISSION)
                .where(SUBMISSION.ID.eq(submission))
                .fetchSingle()
                .value1()

        fun events() = auditLog.eventsFor(dsl, firm, AuditEntity.SUBMISSION, submission)
    }

    /** Fires [event] through the method a caller would use for it. */
    private fun fire(
        tx: DSLContext,
        s: Scenario,
        event: SubmissionEvent,
    ): SubmissionStatus =
        when (event) {
            SubmissionEvent.ASSIGN -> machine.assign(tx, s.actor, s.submission, s.user)
            SubmissionEvent.DECLINE -> machine.decline(tx, s.actor, s.submission, DeclineReason.OUTSIDE_PRACTICE_AREA)
            else -> machine.apply(tx, s.actor, s.submission, event)
        }

    @ParameterizedTest(name = "{0} + {1} -> {2}")
    @MethodSource("allowedPairs")
    fun `an allowed transition updates the status and writes exactly one audit event`(
        from: SubmissionStatus,
        event: SubmissionEvent,
        to: SubmissionStatus,
    ) {
        val s = Scenario(from)

        assertEquals(to, fire(dsl, s, event))

        assertEquals(to, s.status())
        val audit = s.events().single()
        assertEquals(event.auditAction, audit.action)
        assertEquals(s.user, audit.actorId)
        val metadata = metadataOf(audit.id)
        assertEquals(from.literal, metadata["fromStatus"])
        assertEquals(to.literal, metadata["toStatus"])
    }

    @ParameterizedTest(name = "{0} + {1}")
    @MethodSource("refusedPairs")
    fun `a refused transition is a 409 and changes nothing`(
        from: SubmissionStatus,
        event: SubmissionEvent,
    ) {
        val s = Scenario(from)

        val error = assertThrows<ApiException> { fire(dsl, s, event) }

        assertEquals(HttpStatus.CONFLICT, error.status)
        assertEquals("INVALID_STATE", error.code)
        assertEquals(from, s.status())
        assertEquals(emptyList<Any>(), s.events())
    }

    @Test
    fun `assign stores the assignee and records it in the audit event`() {
        val s = Scenario()
        val assignee = fixtures.lawyer(s.firm)

        machine.assign(dsl, s.actor, s.submission, assignee)

        assertEquals(assignee, assignedTo(s.submission))
        assertEquals(assignee.toString(), metadataOf(s.events().single().id)["assigneeId"])
    }

    @Test
    fun `assign refuses a user from another firm, a disabled user, or an unknown user`() {
        val s = Scenario()
        val otherFirmUser = fixtures.staff(fixtures.firm())
        val disabled = fixtures.staff(s.firm)
        dsl
            .update(APP_USER)
            .set(APP_USER.DISABLED_AT, OffsetDateTime.now())
            .where(APP_USER.ID.eq(disabled))
            .execute()

        listOf(otherFirmUser, disabled, UUID.randomUUID()).forEach { assignee ->
            val error = assertThrows<ApiException> { machine.assign(dsl, s.actor, s.submission, assignee) }
            assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, error.status)
            assertEquals("userId", error.fields!!.single().field)
        }
        assertEquals(SubmissionStatus.NEW, s.status())
        assertNull(assignedTo(s.submission))
        assertEquals(emptyList<Any>(), s.events())
    }

    @Test
    fun `decline stores the reason code on the submission and in the audit event`() {
        val s = Scenario(SubmissionStatus.TRIAGE)

        machine.decline(dsl, s.actor, s.submission, DeclineReason.CONFLICT_OF_INTEREST)

        assertEquals(
            DeclineReason.CONFLICT_OF_INTEREST,
            dsl
                .select(SUBMISSION.DECLINE_REASON)
                .from(SUBMISSION)
                .where(SUBMISSION.ID.eq(s.submission))
                .fetchSingle()
                .value1(),
        )
        assertEquals("conflict_of_interest", metadataOf(s.events().single().id)["reasonCode"])
    }

    @Test
    fun `a system transition records no actor and keeps the caller's metadata`() {
        val s = Scenario(SubmissionStatus.AUTHORIZED)
        val draft = fixtures.draft(s.submission)

        machine.apply(dsl, AuditActor(s.firm, null), s.submission, SubmissionEvent.DRAFT_COMPLETED, mapOf("draftId" to draft))

        val event = s.events().single()
        assertNull(event.actorId)
        assertEquals(draft.toString(), metadataOf(event.id)["draftId"])
    }

    @Test
    fun `apply refuses assign and decline, which need their own data`() {
        val s = Scenario()
        assertThrows<IllegalArgumentException> { machine.apply(dsl, s.actor, s.submission, SubmissionEvent.ASSIGN) }
        assertThrows<IllegalArgumentException> { machine.apply(dsl, s.actor, s.submission, SubmissionEvent.DECLINE) }
    }

    @Test
    fun `a submission of another firm is not found and is left unchanged`() {
        val s = Scenario(SubmissionStatus.TRIAGE)
        val outsider = AuditActor(fixtures.firm(), null)

        val error = assertThrows<ApiException> { machine.apply(dsl, outsider, s.submission, SubmissionEvent.ACCEPT) }

        assertEquals(HttpStatus.NOT_FOUND, error.status)
        assertEquals(SubmissionStatus.TRIAGE, s.status())
    }

    @Test
    fun `a failed transaction rolls back both the status change and its audit event`() {
        val s = Scenario(SubmissionStatus.TRIAGE)

        assertThrows<IllegalStateException> {
            dsl.transaction { cfg ->
                machine.apply(DSL.using(cfg), s.actor, s.submission, SubmissionEvent.ACCEPT)
                error("caller failed after the transition")
            }
        }

        assertEquals(SubmissionStatus.TRIAGE, s.status())
        assertEquals(emptyList<Any>(), s.events())
    }

    @Test
    fun `concurrent transitions on one submission run one at a time, so only one accept succeeds`() {
        val s = Scenario(SubmissionStatus.TRIAGE)
        postgres.connect().use { first ->
            postgres.connect().use { second ->
                first.autoCommit = false
                machine.apply(DSL.using(first, SQLDialect.POSTGRES), s.actor, s.submission, SubmissionEvent.ACCEPT)

                val competing =
                    CompletableFuture.supplyAsync {
                        runCatching {
                            DSL.using(second, SQLDialect.POSTGRES).transactionResult { cfg ->
                                machine.apply(DSL.using(cfg), s.actor, s.submission, SubmissionEvent.ACCEPT)
                            }
                        }
                    }
                Thread.sleep(300)
                assertFalse(competing.isDone, "the second accept should wait for the first transaction's lock")
                first.commit()

                val error = competing.get(10, TimeUnit.SECONDS).exceptionOrNull()
                assertEquals("INVALID_STATE", (error as ApiException).code)
            }
        }
        assertEquals(1, s.events().size)
    }

    private fun assignedTo(submission: UUID) =
        dsl
            .select(SUBMISSION.ASSIGNED_TO)
            .from(SUBMISSION)
            .where(SUBMISSION.ID.eq(submission))
            .fetchSingle()
            .value1()

    private fun metadataOf(eventId: UUID): Map<String, String> =
        dsl
            .fetch("SELECT key, value FROM audit_log, jsonb_each_text(metadata) WHERE id = ?", eventId)
            .associate { it.get(0, String::class.java) to it.get(1, String::class.java) }

    companion object {
        private fun pairs() = SubmissionTransitionTest.everyPair().map { it.get() }

        @JvmStatic
        fun allowedPairs(): List<Arguments> = pairs().filter { it[2] != null }.map { Arguments.of(*it) }

        @JvmStatic
        fun refusedPairs(): List<Arguments> = pairs().filter { it[2] == null }.map { Arguments.of(it[0], it[1]) }
    }
}
