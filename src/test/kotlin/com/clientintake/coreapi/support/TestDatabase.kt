package com.clientintake.coreapi.support

import com.clientintake.coreapi.db.CHANGELOG
import com.clientintake.coreapi.db.migrate
import com.clientintake.coreapi.db.runLiquibase
import liquibase.command.CommandScope
import liquibase.command.core.RollbackCountCommandStep
import liquibase.command.core.helpers.DbUrlConnectionArgumentsCommandStep
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.assertThrows
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicInteger

/** A database of its own for one test class, in the test JVM's shared Postgres. */
class TestDatabase(
    val jdbcUrl: String,
    val username: String,
    val password: String,
) {
    fun connect(): Connection = DriverManager.getConnection(jdbcUrl, username, password)

    /** Points a Micronaut context's default datasource here. */
    fun properties(): Map<String, String> =
        mapOf(
            "datasources.default.url" to jdbcUrl,
            "datasources.default.username" to username,
            "datasources.default.password" to password,
        )
}

/**
 * One Postgres container per test JVM, matching production's major version. It starts on first use and Testcontainers
 * removes it when the JVM exits. Each test class takes a database of its own, so classes never see each other's rows:
 * [migratedDatabase] clones a template migrated once per JVM, which takes milliseconds instead of a container start and
 * a Liquibase run.
 */
object TestPostgres {
    private val container: PostgreSQLContainer by lazy {
        PostgreSQLContainer("postgres:17-alpine")
            // Throwaway data: skip durability. Room for every class's pool in one JVM.
            .withCommand("postgres -c fsync=off -c synchronous_commit=off -c full_page_writes=off -c max_connections=300")
            .apply { start() }
    }
    private val count = AtomicInteger()

    private val migratedTemplate: String by lazy {
        create("migrated_template").also { name -> database(name).connect().use { migrate(it) } }
    }

    /** A new database with every changeset applied (no rows, no P0 firm). */
    fun migratedDatabase(): TestDatabase = database(create("test_${count.incrementAndGet()}", template = migratedTemplate))

    /** A new database with nothing in it, not even the schema. */
    fun emptyDatabase(): TestDatabase = database(create("empty_${count.incrementAndGet()}"))

    @Synchronized
    private fun create(
        name: String,
        template: String = "template0",
    ): String {
        DriverManager.getConnection(container.jdbcUrl, container.username, container.password).use { admin ->
            admin.createStatement().use { it.execute("CREATE DATABASE $name TEMPLATE $template") }
        }
        return name
    }

    private fun database(name: String) =
        TestDatabase(
            jdbcUrl = "jdbc:postgresql://${container.host}:${container.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT)}/$name",
            username = container.username,
            password = container.password,
        )
}

/** Rolls back every applied changeset, using each changeset's rollback SQL. */
fun rollbackAll(connection: Connection) = rollback(connection, Int.MAX_VALUE)

/** Rolls back the last [count] changesets. */
fun rollback(
    connection: Connection,
    count: Int,
) {
    runLiquibase(connection) { database ->
        CommandScope(*RollbackCountCommandStep.COMMAND_NAME)
            .addArgumentValue(DbUrlConnectionArgumentsCommandStep.DATABASE_ARG, database)
            .addArgumentValue("changelogFile", CHANGELOG)
            .addArgumentValue(RollbackCountCommandStep.COUNT_ARG, count)
            .execute()
    }
}

/** Runs [sql] and returns the first column of every row. */
fun Connection.queryColumn(sql: String): List<Any?> =
    createStatement().use { statement ->
        statement.executeQuery(sql).use { rows ->
            buildList { while (rows.next()) add(rows.getObject(1)) }
        }
    }

/** Asserts that [block] fails with a database error carrying the [expected] SQLState. */
fun assertSqlState(
    expected: String,
    block: () -> Unit,
) {
    val error = assertThrows<Exception>(block)
    val sqlException =
        generateSequence<Throwable>(error) { it.cause }.filterIsInstance<SQLException>().firstOrNull()
            ?: throw AssertionError("Expected SQLState $expected but got $error", error)
    assertEquals(expected, sqlException.sqlState, sqlException.message)
}
