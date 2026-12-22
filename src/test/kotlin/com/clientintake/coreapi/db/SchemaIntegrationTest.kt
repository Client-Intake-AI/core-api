package com.clientintake.coreapi.db

import com.clientintake.coreapi.db.jooq.enums.ConflictRelationship
import com.clientintake.coreapi.db.jooq.enums.ConflictResolution
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_MATCH
import com.clientintake.coreapi.db.jooq.tables.references.CONFLICT_RECORD
import com.clientintake.coreapi.support.Fixtures
import com.clientintake.coreapi.support.TestPostgres
import com.clientintake.coreapi.support.assertSqlState
import com.clientintake.coreapi.support.queryColumn
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.time.OffsetDateTime
import java.util.UUID

/** Schema shape and database-enforced rules. Postgres error codes: 22P02 bad enum, 23502 not null, 23503 FK, 23505 unique, 23514 check. */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SchemaIntegrationTest {
    private val connection = TestPostgres.migratedDatabase().connect()
    private val dsl = DSL.using(connection, SQLDialect.POSTGRES)
    private val fixtures = Fixtures(dsl)

    @AfterAll
    fun stop() {
        connection.close()
    }

    /** One row in every table, all owned by one firm. */
    private inner class Graph {
        val firm = fixtures.firm()
        val lawyer = fixtures.lawyer(firm)
        val submission = fixtures.submission(firm)
        val record = fixtures.conflictRecord(firm, lawyer, normalizedName = "graph ${UUID.randomUUID()}")
        val match = fixtures.conflictMatch(submission, record)
        val draft = fixtures.draft(submission)

        init {
            fixtures.attachment(firm)
            fixtures.conflictImport(firm, lawyer)
        }
    }

    // `?` marks a nullable column.
    private val expectedColumns =
        mapOf(
            "firm" to "id name conflict_list_updated_at? created_at",
            "app_user" to "id firm_id name email role? lso_number? created_at firebase_uid disabled_at? status approved_at? approved_by?",
            "submission" to
                "id firm_id matter_type client_name client_email client_phone? answers " +
                "disclaimer_acknowledged_at status conflict_status conflict_checked_at? assigned_to? created_at decline_reason? " +
                "questions conflict_no_other_parties",
            "attachment" to "id firm_id submission_id? storage_key filename mime size scan_status created_at category?",
            "conflict_import" to "id firm_id uploaded_by filename rows_added rows_updated rows_failed created_at",
            "conflict_import_preview" to "id firm_id uploaded_by file_sha256 list_version? expires_at import_id? created_at",
            "conflict_record" to
                "id firm_id name normalized_name entity_type? relationship file_number? matter_status? date_opened? " +
                "date_closed? responsible_lawyer? aliases notes? created_by updated_by? import_id? created_at " +
                "updated_at deleted_at?",
            "conflict_match" to
                "id submission_id record_id entered_name matched_on risk resolution? resolved_by? resolved_at? " +
                "superseded_at? created_at",
            "lawyer_authorization" to "id submission_id lawyer_id lso_number created_at",
            "draft" to
                "id submission_id version status analysis? body? model? prompt_version? template_version? " +
                "error_code? created_at place_of_trial? simplified provider? document?",
            "certification" to "id draft_id lawyer_id lso_number facts_verified law_confirmed created_at",
            "audit_log" to "id firm_id actor_id? action entity entity_id metadata created_at",
            "job" to
                "id type entity_id status attempts max_attempts run_at locked_by? locked_until? error_code? " +
                "created_at finished_at?",
        ).mapValues { (_, columns) -> columns.split(" ").toSet() }

    @Test
    fun `every table has exactly the expected columns and nullability`() {
        val actual =
            connection
                .queryColumn(
                    """
                    SELECT table_name || ' ' || column_name || CASE is_nullable WHEN 'YES' THEN '?' ELSE '' END
                    FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name NOT LIKE 'databasechangelog%'
                    """,
                ).map { (it as String).split(" ") }
                .groupBy({ it[0] }, { it[1] })
                .mapValues { it.value.toSet() }

        assertEquals(expectedColumns, actual)
    }

    @Test
    fun `foreign keys are in place and none cascades or nulls on delete`() {
        // confdeltype 'a' = NO ACTION: deleting a referenced row fails instead of touching the referencing rows.
        val expected =
            setOf(
                "app_user.firm_id -> firm",
                "app_user.approved_by -> app_user",
                "submission.firm_id -> firm",
                "submission.assigned_to -> app_user",
                "attachment.firm_id -> firm",
                "attachment.submission_id -> submission",
                "conflict_import.firm_id -> firm",
                "conflict_import.uploaded_by -> app_user",
                "conflict_import_preview.firm_id -> firm",
                "conflict_import_preview.uploaded_by -> app_user",
                "conflict_import_preview.import_id -> conflict_import",
                "conflict_record.firm_id -> firm",
                "conflict_record.created_by -> app_user",
                "conflict_record.updated_by -> app_user",
                "conflict_record.import_id -> conflict_import",
                "conflict_match.submission_id -> submission",
                "conflict_match.record_id -> conflict_record",
                "conflict_match.resolved_by -> app_user",
                "lawyer_authorization.submission_id -> submission",
                "lawyer_authorization.lawyer_id -> app_user",
                "draft.submission_id -> submission",
                "certification.draft_id -> draft",
                "certification.lawyer_id -> app_user",
                "audit_log.firm_id -> firm",
                "audit_log.actor_id -> app_user",
            ).map { "$it (a)" }.toSet()

        val actual =
            connection
                .queryColumn(
                    """
                    SELECT c.conrelid::regclass || '.' || a.attname || ' -> ' || c.confrelid::regclass
                        || ' (' || c.confdeltype::text || ')'
                    FROM pg_constraint c
                    JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = ANY (c.conkey)
                    WHERE c.contype = 'f' AND c.connamespace = 'public'::regnamespace
                    """,
                ).toSet()

        assertEquals(expected, actual)
    }

    @Test
    fun `deleting a submission with an authorization fails instead of removing the authorization`() {
        val firm = fixtures.firm()
        val lawyer = fixtures.lawyer(firm)
        val submission = fixtures.submission(firm)
        execute(
            "INSERT INTO lawyer_authorization (submission_id, lawyer_id, lso_number) " +
                "VALUES ('$submission', '$lawyer', '12345A')",
        )

        assertSqlState("23503") { execute("DELETE FROM submission WHERE id = '$submission'") }
        assertEquals(
            listOf(1L),
            connection.queryColumn("SELECT count(*) FROM lawyer_authorization WHERE submission_id = '$submission'"),
        )
    }

    @Test
    fun `deleting a draft with a certification fails instead of removing the certification`() {
        val graph = Graph()
        execute(
            "INSERT INTO certification (draft_id, lawyer_id, lso_number, facts_verified, law_confirmed) " +
                "VALUES ('${graph.draft}', '${graph.lawyer}', '12345A', true, true)",
        )

        assertSqlState("23503") { execute("DELETE FROM draft WHERE id = '${graph.draft}'") }
        assertEquals(listOf(1L), connection.queryColumn("SELECT count(*) FROM certification WHERE draft_id = '${graph.draft}'"))
    }

    @Test
    fun `deleting a user or firm referenced by the audit log fails instead of removing audit events`() {
        val graph = Graph()
        execute(
            "INSERT INTO audit_log (firm_id, actor_id, action, entity, entity_id) " +
                "VALUES ('${graph.firm}', '${graph.lawyer}', 'conflict_resolved', 'conflict_match', '${graph.match}')",
        )

        assertSqlState("23503") { execute("DELETE FROM app_user WHERE id = '${graph.lawyer}'") }
        assertSqlState("23503") { execute("DELETE FROM firm WHERE id = '${graph.firm}'") }
        assertEquals(listOf(1L), connection.queryColumn("SELECT count(*) FROM audit_log WHERE entity_id = '${graph.match}'"))
    }

    @Test
    fun `rows pointing at a missing parent are rejected`() {
        assertSqlState("23503") {
            execute("INSERT INTO conflict_import (firm_id, uploaded_by, filename) VALUES (gen_random_uuid(), gen_random_uuid(), 'x.xlsx')")
        }
    }

    @Test
    fun `required columns reject null`() {
        val firm = fixtures.firm()
        assertSqlState("23502") { execute("INSERT INTO firm (name) VALUES (NULL)") }
        assertSqlState("23502") {
            execute(
                "INSERT INTO app_user (firm_id, name, email, role, firebase_uid) VALUES ('$firm', 'Staff', NULL, 'staff', 'uid-null-email')",
            )
        }
    }

    @ParameterizedTest(name = "{0}.{1}")
    @CsvSource(
        "app_user, role",
        "app_user, status",
        "submission, matter_type",
        "submission, status",
        "submission, conflict_status",
        "submission, decline_reason",
        "attachment, scan_status",
        "attachment, category",
        "conflict_record, entity_type",
        "conflict_record, relationship",
        "conflict_record, matter_status",
        "conflict_match, risk",
        "conflict_match, resolution",
        "conflict_match, matched_on",
        "draft, status",
        "job, status",
    )
    fun `invalid enum values are rejected`(
        table: String,
        column: String,
    ) {
        Graph()
        assertSqlState("22P02") { execute("UPDATE $table SET $column = 'not_a_valid_value'") }
    }

    @Test
    fun `enum values match the design`() {
        val expected =
            mapOf(
                "user_role" to "lawyer staff",
                "user_status" to "pending active rejected",
                "matter_type" to "pi_motor_vehicle pi_slip_and_fall",
                "submission_status" to "new triage conflict_review authorized drafted certified declined",
                "conflict_status" to "pending clear review_needed resolved failed",
                "scan_status" to "pending clean infected failed",
                "attachment_category" to "police_report medical income photos",
                "conflict_entity_type" to "individual organization",
                "conflict_relationship" to "current_client former_client adverse_party related_party",
                "conflict_matter_status" to "open closed",
                "conflict_risk" to "exact possible",
                "conflict_resolution" to "no-conflict consent decline",
                "conflict_matched_on" to "name alias",
                "draft_status" to "queued running completed failed",
                "job_status" to "pending running succeeded failed",
                "decline_reason" to
                    "conflict_of_interest outside_practice_area limitation_period_expired insufficient_merit " +
                    "duplicate_submission other",
            ).mapValues { it.value.split(" ") }

        val actual =
            connection
                .queryColumn(
                    "SELECT t.typname || ' ' || string_agg(e.enumlabel, ' ' ORDER BY e.enumsortorder) " +
                        "FROM pg_enum e JOIN pg_type t ON t.oid = e.enumtypid GROUP BY t.typname",
                ).map { (it as String).split(" ") }
                .associate { it.first() to it.drop(1) }

        assertEquals(expected, actual)
    }

    @Test
    fun `active conflict records are unique on firm, normalized name, relationship, and file number`() {
        val firm = fixtures.firm()
        val user = fixtures.lawyer(firm)
        fixtures.conflictRecord(firm, user, fileNumber = "F-1")

        assertSqlState("23505") { fixtures.conflictRecord(firm, user, fileNumber = "F-1") }
    }

    @Test
    fun `a missing file number still counts toward conflict record uniqueness`() {
        val firm = fixtures.firm()
        val user = fixtures.lawyer(firm)
        fixtures.conflictRecord(firm, user, fileNumber = null)

        assertSqlState("23505") { fixtures.conflictRecord(firm, user, fileNumber = null) }
    }

    @Test
    fun `conflict records differing in any key column can coexist`() {
        val firm = fixtures.firm()
        val user = fixtures.lawyer(firm)
        fixtures.conflictRecord(firm, user)

        assertDoesNotThrow {
            fixtures.conflictRecord(firm, user, fileNumber = "F-2")
            fixtures.conflictRecord(firm, user, relationship = ConflictRelationship.ADVERSE_PARTY)
            fixtures.conflictRecord(firm, user, normalizedName = "john doe")
            val otherFirm = fixtures.firm()
            fixtures.conflictRecord(otherFirm, fixtures.lawyer(otherFirm))
        }
    }

    @Test
    fun `a soft-deleted conflict record does not block re-adding the same entry`() {
        val firm = fixtures.firm()
        val user = fixtures.lawyer(firm)
        val deleted = fixtures.conflictRecord(firm, user)
        dsl
            .update(CONFLICT_RECORD)
            .set(CONFLICT_RECORD.DELETED_AT, OffsetDateTime.now())
            .where(CONFLICT_RECORD.ID.eq(deleted))
            .execute()

        assertDoesNotThrow { fixtures.conflictRecord(firm, user) }
    }

    @Test
    fun `an active lawyer must have an LSO number`() {
        val firm = fixtures.firm()

        fun insertUser(role: String) =
            execute(
                "INSERT INTO app_user (firm_id, name, email, role, firebase_uid) " +
                    "VALUES ('$firm', 'User', '${UUID.randomUUID()}@example.test', '$role', '${UUID.randomUUID()}')",
            )

        assertSqlState("23514") { insertUser("lawyer") }
        assertDoesNotThrow { insertUser("staff") }
    }

    @Test
    fun `an active user must have a role, a pending or rejected one needn't`() {
        val firm = fixtures.firm()

        fun insertUser(
            status: String,
            role: String?,
        ) = execute(
            "INSERT INTO app_user (firm_id, name, email, status, role, firebase_uid) VALUES ('$firm', 'User', " +
                "'${UUID.randomUUID()}@example.test', '$status', ${role?.let { "'$it'" } ?: "NULL"}, '${UUID.randomUUID()}')",
        )

        assertSqlState("23514") { insertUser("active", null) }
        assertDoesNotThrow { insertUser("pending", null) }
        assertDoesNotThrow { insertUser("rejected", null) }
        // A pending lawyer may still lack an LSO number; approval must set it.
        assertDoesNotThrow { insertUser("pending", "lawyer") }
    }

    @Test
    fun `a user is active unless created otherwise`() {
        val user = fixtures.staff(fixtures.firm())

        assertEquals(listOf<Any?>("active"), connection.queryColumn("SELECT status FROM app_user WHERE id = '$user'"))
    }

    @Test
    fun `every user has a firebase uid and no two users share one`() {
        val firm = fixtures.firm()

        fun insertUser(uid: String?) =
            execute(
                "INSERT INTO app_user (firm_id, name, email, role, firebase_uid) " +
                    "VALUES ('$firm', 'User', '${UUID.randomUUID()}@example.test', 'staff', ${uid?.let { "'$it'" } ?: "NULL"})",
            )

        assertSqlState("23502") { insertUser(null) }
        insertUser("shared-uid")
        assertSqlState("23505") { insertUser("shared-uid") }
    }

    @Test
    fun `a conflict match resolution records who resolved it and when`() {
        val graph = Graph()
        assertSqlState("23514") { execute("UPDATE conflict_match SET resolution = 'consent' WHERE id = '${graph.match}'") }

        val updated =
            dsl
                .update(CONFLICT_MATCH)
                .set(CONFLICT_MATCH.RESOLUTION, ConflictResolution.NO_CONFLICT)
                .set(CONFLICT_MATCH.RESOLVED_BY, graph.lawyer)
                .set(CONFLICT_MATCH.RESOLVED_AT, OffsetDateTime.now())
                .where(CONFLICT_MATCH.ID.eq(graph.match))
                .execute()
        assertEquals(1, updated)
        assertEquals(
            listOf("no-conflict"),
            connection.queryColumn("SELECT resolution::text FROM conflict_match WHERE id = '${graph.match}'"),
        )
    }

    @Test
    fun `a completed draft must record its output, document, model, prompt version, and template version`() {
        val graph = Graph()
        val output = "analysis = '{}', body = 'x', model = 'm', prompt_version = 'p1', template_version = 't1'"
        assertSqlState("23514") { execute("UPDATE draft SET status = 'completed', body = 'x' WHERE id = '${graph.draft}'") }
        assertSqlState("23514") { execute("UPDATE draft SET status = 'completed', $output WHERE id = '${graph.draft}'") }
        assertDoesNotThrow {
            execute("UPDATE draft SET status = 'completed', $output, document = '{}' WHERE id = '${graph.draft}'")
        }
    }

    @Test
    fun `a new attachment must have a category`() {
        val firm = fixtures.firm()
        assertSqlState("23514") {
            execute(
                "INSERT INTO attachment (firm_id, storage_key, filename, mime, size) " +
                    "VALUES ('$firm', 'k-${UUID.randomUUID()}', 'a.pdf', 'application/pdf', 1)",
            )
        }
    }

    @Test
    fun `draft versions are unique per submission`() {
        val graph = Graph()
        assertSqlState("23505") { fixtures.draft(graph.submission, version = 1) }
        assertDoesNotThrow { fixtures.draft(graph.submission, version = 2) }
    }

    @Test
    fun `a certification requires both attestations and is one per draft`() {
        val graph = Graph()

        fun certify(attestations: String) =
            execute(
                "INSERT INTO certification (draft_id, lawyer_id, lso_number, facts_verified, law_confirmed) " +
                    "VALUES ('${graph.draft}', '${graph.lawyer}', '12345A', $attestations)",
            )

        assertSqlState("23514") { certify("true, false") }
        assertSqlState("23514") { certify("false, true") }
        certify("true, true")
        assertSqlState("23505") { certify("true, true") }
    }

    @Test
    fun `a submission has a decline reason exactly when it is declined`() {
        val firm = fixtures.firm()
        val submission = fixtures.submission(firm)

        assertSqlState("23514") { execute("UPDATE submission SET status = 'declined' WHERE id = '$submission'") }
        assertSqlState("23514") { execute("UPDATE submission SET decline_reason = 'other' WHERE id = '$submission'") }
        assertDoesNotThrow {
            execute("UPDATE submission SET status = 'declined', decline_reason = 'duplicate_submission' WHERE id = '$submission'")
        }
    }

    @Test
    fun `the submission queue index covers firm, status, conflict status, and created at`() {
        val definitions = connection.queryColumn("SELECT indexdef FROM pg_indexes WHERE tablename = 'submission'")

        assertTrue(
            definitions.any { (it as String).endsWith("(firm_id, status, conflict_status, created_at DESC)") },
            "submission indexes: $definitions",
        )
    }

    private fun execute(sql: String) {
        connection.createStatement().use { it.execute(sql) }
    }
}
