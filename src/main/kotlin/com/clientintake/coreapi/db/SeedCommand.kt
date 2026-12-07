package com.clientintake.coreapi.db

import com.clientintake.coreapi.config.DATABASE_REQUIRED_ENV
import com.clientintake.coreapi.config.exitIfEnvMissing
import com.clientintake.coreapi.db.jooq.tables.references.FIRM
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.util.UUID
import kotlin.system.exitProcess

/** The single P0 firm. Fixed so every environment, and code that needs "the firm" before multi-tenancy, agrees on it. */
val P0_FIRM_ID: UUID = UUID.fromString("a2b5519f-27f4-4e81-acb5-f2e717e168d0")

/** Creates the P0 firm if it doesn't exist. Returns true if it was created. Never renames an existing firm. */
fun seedP0Firm(
    connection: Connection,
    firmName: String,
): Boolean =
    DSL
        .using(connection, SQLDialect.POSTGRES)
        .insertInto(FIRM)
        .set(FIRM.ID, P0_FIRM_ID)
        .set(FIRM.NAME, firmName)
        .onConflict(FIRM.ID)
        .doNothing()
        .execute() == 1

/** `./gradlew seed --args="<firm name>"`: creates the P0 firm. Idempotent. Run after `migrate`. */
fun main(args: Array<String>) {
    // Gradle's --args splits on spaces, so the words are joined back into one name.
    val firmName = args.joinToString(" ").trim()
    if (firmName.isEmpty()) {
        System.err.println("Usage: seed <firm name>")
        exitProcess(2)
    }
    exitIfEnvMissing(DATABASE_REQUIRED_ENV)
    val created = connectFromEnv().use { seedP0Firm(it, firmName) }
    LoggerFactory.getLogger("seed").info("P0 firm {} {}", P0_FIRM_ID, if (created) "created" else "already exists")
}
