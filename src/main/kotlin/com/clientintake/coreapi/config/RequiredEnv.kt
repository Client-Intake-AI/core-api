package com.clientintake.coreapi.config

import kotlin.system.exitProcess

/** Env vars the database commands (migrate, seed) need. */
val DATABASE_REQUIRED_ENV = listOf("DATABASE_URL", "DATABASE_USER", "DATABASE_PASSWORD")

/** Env vars the API needs. Keep `.env.example` in sync (a test checks it). */
val API_REQUIRED_ENV = DATABASE_REQUIRED_ENV + "CORS_ALLOWED_ORIGINS"

/** Env vars the worker needs. */
val WORKER_REQUIRED_ENV = DATABASE_REQUIRED_ENV

fun missingEnv(
    required: List<String>,
    env: Map<String, String>,
): List<String> = required.filter { env[it].isNullOrBlank() }

fun missingEnvMessage(missing: List<String>): String =
    "Missing required environment variables: ${missing.joinToString(", ")}. See .env.example."

/** Fails fast at startup, before Micronaut tries (and fails less clearly) to resolve config placeholders. */
fun exitIfEnvMissing(
    required: List<String>,
    env: Map<String, String> = System.getenv(),
) {
    val missing = missingEnv(required, env)
    if (missing.isNotEmpty()) {
        System.err.println(missingEnvMessage(missing))
        exitProcess(1)
    }
}
