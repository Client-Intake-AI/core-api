package com.clientintake.coreapi.db

import com.clientintake.coreapi.config.DATABASE_REQUIRED_ENV
import com.clientintake.coreapi.config.exitIfEnvMissing
import org.slf4j.LoggerFactory

/** `./gradlew migrate`: applies pending Liquibase changesets. Deploys run this before new code takes traffic. */
fun main() {
    exitIfEnvMissing(DATABASE_REQUIRED_ENV)
    connectFromEnv().use { migrate(it) }
    LoggerFactory.getLogger("migrate").info("Database migrated")
}
