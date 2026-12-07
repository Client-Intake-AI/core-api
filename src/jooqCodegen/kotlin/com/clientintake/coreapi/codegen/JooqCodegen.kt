package com.clientintake.coreapi.codegen

import liquibase.Scope
import liquibase.UpdateSummaryOutputEnum
import liquibase.command.CommandScope
import liquibase.command.core.UpdateCommandStep
import liquibase.command.core.helpers.DbUrlConnectionArgumentsCommandStep
import liquibase.command.core.helpers.ShowSummaryArgument
import liquibase.database.DatabaseFactory
import liquibase.database.jvm.JdbcConnection
import liquibase.resource.DirectoryResourceAccessor
import liquibase.ui.LoggerUIService
import org.jooq.codegen.DefaultGeneratorStrategy
import org.jooq.codegen.GenerationTool
import org.jooq.meta.EnumDefinition
import org.jooq.meta.jaxb.Configuration
import org.jooq.meta.jaxb.Database
import org.jooq.meta.jaxb.Generator
import org.jooq.meta.jaxb.Jdbc
import org.jooq.meta.jaxb.Strategy
import org.jooq.meta.jaxb.Target
import org.testcontainers.postgresql.PostgreSQLContainer
import java.io.File
import java.sql.DriverManager
import java.util.logging.Level
import java.util.logging.Logger

// Liquibase logs through java.util.logging. Held in a field: JUL keeps loggers weakly, losing the level.
private val liquibaseLogger: Logger = Logger.getLogger("liquibase")

/**
 * Build-time jOOQ code generation (`./gradlew generateJooq`, run automatically before compiling).
 * Starts a throwaway Postgres, applies the Liquibase changelog, and generates classes from the result,
 * so generated code always matches the real schema.
 *
 * Args: <resources dir holding db/changelog> <output dir>
 */
fun main(args: Array<String>) {
    val (resourcesDir, outputDir) = args
    liquibaseLogger.level = Level.WARNING
    PostgreSQLContainer("postgres:17-alpine").use { postgres ->
        postgres.start()
        migrate(postgres, File(resourcesDir))
        GenerationTool.generate(configuration(postgres, outputDir))
    }
}

private fun migrate(
    postgres: PostgreSQLContainer,
    resourcesDir: File,
) {
    DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
        val database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(JdbcConnection(connection))
        val scope =
            mapOf(
                Scope.Attr.resourceAccessor.name to DirectoryResourceAccessor(resourcesDir),
                Scope.Attr.ui.name to LoggerUIService(),
                "liquibase.analytics.enabled" to false,
            )
        Scope.child(scope) {
            CommandScope(*UpdateCommandStep.COMMAND_NAME)
                .addArgumentValue(DbUrlConnectionArgumentsCommandStep.DATABASE_ARG, database)
                .addArgumentValue(UpdateCommandStep.CHANGELOG_FILE_ARG, "db/changelog/db.changelog-master.yaml")
                .addArgumentValue(ShowSummaryArgument.SHOW_SUMMARY_OUTPUT, UpdateSummaryOutputEnum.LOG)
                .execute()
        }
    }
}

private fun configuration(
    postgres: PostgreSQLContainer,
    outputDir: String,
): Configuration =
    Configuration()
        .withJdbc(
            Jdbc()
                .withDriver("org.postgresql.Driver")
                .withUrl(postgres.jdbcUrl)
                .withUser(postgres.username)
                .withPassword(postgres.password),
        ).withGenerator(
            Generator()
                .withName("org.jooq.codegen.KotlinGenerator")
                .withStrategy(Strategy().withName(EnumConstantStrategy::class.java.name))
                .withDatabase(
                    Database()
                        .withName("org.jooq.meta.postgres.PostgresDatabase")
                        .withInputSchema("public")
                        .withExcludes("databasechangelog|databasechangeloglock"),
                ).withTarget(
                    Target()
                        .withPackageName("com.clientintake.coreapi.db.jooq")
                        .withDirectory(outputDir),
                ),
        )

/** Enum constants in UPPER_SNAKE_CASE (`no-conflict` → NO_CONFLICT). The default lowercase `name` would clash with Enum.name. */
class EnumConstantStrategy : DefaultGeneratorStrategy() {
    override fun getJavaEnumLiteral(
        definition: EnumDefinition,
        literal: String,
    ): String = literal.uppercase().replace('-', '_')
}
