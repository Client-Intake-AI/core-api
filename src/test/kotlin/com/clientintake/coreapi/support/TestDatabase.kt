package com.clientintake.coreapi.support

import com.clientintake.coreapi.db.CHANGELOG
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

/** A throwaway Postgres matching production's major version. Call [connect] after starting it. */
fun postgresContainer(): PostgreSQLContainer = PostgreSQLContainer("postgres:17-alpine")

fun PostgreSQLContainer.connect(): Connection = DriverManager.getConnection(jdbcUrl, username, password)

/** Rolls back every applied changeset, using each changeset's rollback SQL. */
fun rollbackAll(connection: Connection) {
    runLiquibase(connection) { database ->
        CommandScope(*RollbackCountCommandStep.COMMAND_NAME)
            .addArgumentValue(DbUrlConnectionArgumentsCommandStep.DATABASE_ARG, database)
            .addArgumentValue("changelogFile", CHANGELOG)
            .addArgumentValue(RollbackCountCommandStep.COUNT_ARG, Int.MAX_VALUE)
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
