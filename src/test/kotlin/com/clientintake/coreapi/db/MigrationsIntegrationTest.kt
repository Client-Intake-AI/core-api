package com.clientintake.coreapi.db

import com.clientintake.coreapi.support.TestPostgres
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
}
