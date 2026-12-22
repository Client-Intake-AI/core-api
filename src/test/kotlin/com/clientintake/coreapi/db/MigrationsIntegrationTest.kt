package com.clientintake.coreapi.db

import com.clientintake.coreapi.support.TestPostgres
import com.clientintake.coreapi.support.assertSqlState
import com.clientintake.coreapi.support.queryColumn
import com.clientintake.coreapi.support.rollback
import com.clientintake.coreapi.support.rollbackAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.Connection

@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MigrationsIntegrationTest {
    private val p0Tables =
        setOf(
            "firm",
            "app_user",
            "submission",
            "attachment",
            "conflict_record",
            "conflict_import",
            "conflict_match",
            "lawyer_authorization",
            "draft",
            "certification",
            "audit_log",
            "job",
            "conflict_import_preview",
        )

    @Test
    fun `migrations apply to an empty database, roll back to empty, and apply again`() {
        TestPostgres.emptyDatabase().connect().use { connection ->
            migrate(connection)
            assertEquals(p0Tables, appTables(connection))
            assertEquals(16, enumTypes(connection).size)

            rollbackAll(connection)
            assertEquals(emptySet<String>(), appTables(connection))
            assertEquals(emptySet<String>(), enumTypes(connection))
            assertEquals(
                emptyList<Any?>(),
                connection.queryColumn("SELECT proname FROM pg_proc WHERE pronamespace = 'public'::regnamespace"),
            )

            migrate(connection)
            assertEquals(p0Tables, appTables(connection))
        }
    }

    @Test
    fun `users created before self sign-up become active and keep their role and LSO number`() {
        TestPostgres.emptyDatabase().connect().use { connection ->
            migrate(connection)
            rollback(connection, 2) // 0010's two changesets
            connection.createStatement().use {
                it.execute("INSERT INTO firm (id, name) VALUES ('00000000-0000-0000-0000-0000000000aa', 'Firm')")
                it.execute(
                    "INSERT INTO app_user (firm_id, name, email, role, lso_number, firebase_uid) " +
                        "VALUES ('00000000-0000-0000-0000-0000000000aa', 'Old Lawyer', 'old@example.test', 'lawyer', '12345A', 'old-uid')",
                )
            }

            migrate(connection)

            assertEquals(
                listOf<Any?>("active lawyer 12345A null null"),
                connection.queryColumn(
                    "SELECT concat_ws(' ', status, role, lso_number, coalesce(approved_at::text, 'null'), " +
                        "coalesce(approved_by::text, 'null')) FROM app_user WHERE firebase_uid = 'old-uid'",
                ),
            )
        }
    }

    @Test
    fun `the questions migration purges test submissions and leaves audit_log append-only`() {
        TestPostgres.emptyDatabase().connect().use { connection ->
            migrate(connection)
            rollback(connection, 4) // 0013, then 0012's three changesets: the purge's rollback does nothing
            connection.createStatement().use { it.execute(PRE_QUESTIONS_DATA) }

            migrate(connection)

            fun count(table: String) = connection.queryColumn("SELECT count(*) FROM $table").single()
            for (table in listOf("submission", "draft", "certification", "lawyer_authorization", "conflict_match")) {
                assertEquals(0L, count(table), table)
            }
            // Kept: the unlinked upload and its clean-up job, the user's event, and the conflict list entry.
            assertEquals(listOf<Any?>("00000000-0000-0000-0000-0000000000a7"), connection.queryColumn("SELECT id::text FROM attachment"))
            assertEquals(listOf<Any?>("attachment_cleanup"), connection.queryColumn("SELECT type FROM job"))
            assertEquals(listOf<Any?>("user_registered"), connection.queryColumn("SELECT action FROM audit_log"))
            assertEquals(1L, count("conflict_record"))
            assertEquals(
                listOf<Any?>("O", "O"),
                connection.queryColumn("SELECT tgenabled::text FROM pg_trigger WHERE tgrelid = 'audit_log'::regclass AND NOT tgisinternal"),
            )
            connection.createStatement().use { statement ->
                assertSqlState("42501") { statement.execute("UPDATE audit_log SET entity = 'x'") }
                assertSqlState("42501") { statement.execute("DELETE FROM audit_log") }
            }
            assertEquals(
                listOf<Any?>("questions"),
                connection.queryColumn(
                    "SELECT column_name FROM information_schema.columns WHERE table_name = 'submission' " +
                        "AND column_name IN ('questions', 'answers_schema_version')",
                ),
            )
        }
    }

    @Test
    fun `migrating an up-to-date database changes nothing`() {
        TestPostgres.migratedDatabase().connect().use { connection ->
            val applied = connection.queryColumn("SELECT count(*) FROM databasechangelog")

            migrate(connection)

            assertEquals(applied, connection.queryColumn("SELECT count(*) FROM databasechangelog"))
        }
    }

    private fun appTables(connection: Connection): Set<String> =
        connection
            .queryColumn(
                """
                SELECT table_name FROM information_schema.tables
                WHERE table_schema = 'public' AND table_name NOT LIKE 'databasechangelog%'
                """,
            ).map { it as String }
            .toSet()

    private fun enumTypes(connection: Connection): Set<String> =
        connection
            .queryColumn(
                "SELECT t.typname FROM pg_type t JOIN pg_namespace n ON n.oid = t.typnamespace " +
                    "WHERE n.nspname = 'public' AND t.typtype = 'e'",
            ).map { it as String }
            .toSet()

    private companion object {
        /** Test data as stored before 0012: a submission with everything that can reference it, and unrelated rows. */
        val PRE_QUESTIONS_DATA =
            """
            INSERT INTO firm (id, name) VALUES ('00000000-0000-0000-0000-0000000000f1', 'Firm');
            INSERT INTO app_user (id, firm_id, name, email, role, lso_number, firebase_uid)
                VALUES ('00000000-0000-0000-0000-0000000000a1', '00000000-0000-0000-0000-0000000000f1', 'Lawyer',
                        'lawyer@example.test', 'lawyer', '12345A', 'lawyer-uid');
            INSERT INTO submission (id, firm_id, matter_type, client_name, client_email, answers, answers_schema_version,
                                    disclaimer_acknowledged_at, status)
                VALUES ('00000000-0000-0000-0000-0000000000a2', '00000000-0000-0000-0000-0000000000f1', 'pi_motor_vehicle',
                        'Client', 'client@example.test', '{}', '2', now(), 'drafted');
            INSERT INTO conflict_record (id, firm_id, name, normalized_name, relationship, created_by)
                VALUES ('00000000-0000-0000-0000-0000000000a3', '00000000-0000-0000-0000-0000000000f1', 'Party', 'party',
                        'adverse_party', '00000000-0000-0000-0000-0000000000a1');
            INSERT INTO conflict_match (id, submission_id, record_id, entered_name, matched_on, risk)
                VALUES ('00000000-0000-0000-0000-0000000000a4', '00000000-0000-0000-0000-0000000000a2',
                        '00000000-0000-0000-0000-0000000000a3', 'Party', 'name', 'exact');
            INSERT INTO lawyer_authorization (submission_id, lawyer_id, lso_number)
                VALUES ('00000000-0000-0000-0000-0000000000a2', '00000000-0000-0000-0000-0000000000a1', '12345A');
            INSERT INTO draft (id, submission_id, version, simplified)
                VALUES ('00000000-0000-0000-0000-0000000000a5', '00000000-0000-0000-0000-0000000000a2', 1, false);
            INSERT INTO certification (draft_id, lawyer_id, lso_number, facts_verified, law_confirmed)
                VALUES ('00000000-0000-0000-0000-0000000000a5', '00000000-0000-0000-0000-0000000000a1', '12345A', true, true);
            INSERT INTO attachment (id, firm_id, submission_id, storage_key, filename, mime, size, category)
                VALUES ('00000000-0000-0000-0000-0000000000a6', '00000000-0000-0000-0000-0000000000f1',
                        '00000000-0000-0000-0000-0000000000a2', 'attachments/linked', 'a.pdf', 'application/pdf', 1, 'medical'),
                       ('00000000-0000-0000-0000-0000000000a7', '00000000-0000-0000-0000-0000000000f1', NULL,
                        'attachments/unlinked', 'b.pdf', 'application/pdf', 1, 'medical');
            INSERT INTO job (type, entity_id, max_attempts) VALUES
                ('conflict_check', '00000000-0000-0000-0000-0000000000a2', 5),
                ('draft_generation', '00000000-0000-0000-0000-0000000000a5', 5),
                ('attachment_scan', '00000000-0000-0000-0000-0000000000a6', 5),
                ('attachment_cleanup', '00000000-0000-0000-0000-0000000000a7', 5);
            INSERT INTO audit_log (firm_id, action, entity, entity_id) VALUES
                ('00000000-0000-0000-0000-0000000000f1', 'submission_assigned', 'submission', '00000000-0000-0000-0000-0000000000a2'),
                ('00000000-0000-0000-0000-0000000000f1', 'draft_requested', 'draft', '00000000-0000-0000-0000-0000000000a5'),
                ('00000000-0000-0000-0000-0000000000f1', 'conflict_resolved', 'conflict_match', '00000000-0000-0000-0000-0000000000a4'),
                ('00000000-0000-0000-0000-0000000000f1', 'attachment_infected', 'attachment', '00000000-0000-0000-0000-0000000000a6'),
                ('00000000-0000-0000-0000-0000000000f1', 'user_registered', 'app_user', '00000000-0000-0000-0000-0000000000a1');
            """.trimIndent()
    }
}
