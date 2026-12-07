package com.clientintake.coreapi.db

import com.clientintake.coreapi.support.connect
import com.clientintake.coreapi.support.postgresContainer
import com.clientintake.coreapi.support.queryColumn
import com.clientintake.coreapi.support.rollbackAll
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.Connection

@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MigrationsIntegrationTest {
    private val postgres = postgresContainer().apply { start() }

    @AfterAll
    fun stop() = postgres.stop()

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
        )

    @Test
    fun `migrations apply to an empty database, roll back to empty, and apply again`() {
        postgres.connect().use { connection ->
            migrate(connection)
            assertEquals(p0Tables, appTables(connection))
            assertEquals(14, enumTypes(connection).size)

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
    fun `migrating an up-to-date database changes nothing`() {
        postgres.connect().use { connection ->
            migrate(connection)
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
