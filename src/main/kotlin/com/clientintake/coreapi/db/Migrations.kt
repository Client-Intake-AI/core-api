package com.clientintake.coreapi.db

import liquibase.Scope
import liquibase.command.CommandScope
import liquibase.command.core.UpdateCommandStep
import liquibase.command.core.helpers.DbUrlConnectionArgumentsCommandStep
import liquibase.database.Database
import liquibase.database.DatabaseFactory
import liquibase.database.jvm.JdbcConnection
import java.sql.Connection
import java.sql.DriverManager

/** The Liquibase changelog that owns the schema (classpath resource). */
const val CHANGELOG = "db/changelog/db.changelog-master.yaml"

/** Applies every pending changeset. Safe to run repeatedly. */
fun migrate(connection: Connection) {
    runLiquibase(connection) { database ->
        CommandScope(*UpdateCommandStep.COMMAND_NAME)
            .addArgumentValue(DbUrlConnectionArgumentsCommandStep.DATABASE_ARG, database)
            .addArgumentValue(UpdateCommandStep.CHANGELOG_FILE_ARG, CHANGELOG)
            .execute()
    }
}

/**
 * Runs a Liquibase command with usage analytics off: nothing about our database leaves the deployment.
 * Liquibase turns autocommit off; the caller's setting is restored afterwards.
 */
fun runLiquibase(
    connection: Connection,
    command: (Database) -> Unit,
) {
    val autoCommit = connection.autoCommit
    try {
        val database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(JdbcConnection(connection))
        Scope.child(mapOf("liquibase.analytics.enabled" to false)) { command(database) }
    } finally {
        connection.autoCommit = autoCommit
    }
}

/** Opens a connection from DATABASE_URL, DATABASE_USER, and DATABASE_PASSWORD. */
fun connectFromEnv(env: Map<String, String> = System.getenv()): Connection =
    DriverManager.getConnection(env["DATABASE_URL"], env["DATABASE_USER"], env["DATABASE_PASSWORD"])
