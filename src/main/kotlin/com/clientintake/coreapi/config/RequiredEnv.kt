package com.clientintake.coreapi.config

import kotlin.system.exitProcess

/** Env vars the database commands (migrate, seed) need. */
val DATABASE_REQUIRED_ENV = listOf("DATABASE_URL", "DATABASE_USER", "DATABASE_PASSWORD")

/** Env vars for the Firebase Admin SDK. The service account isn't needed when FIREBASE_AUTH_EMULATOR_HOST is set. */
val FIREBASE_REQUIRED_ENV = listOf("FIREBASE_PROJECT_ID", "FIREBASE_SERVICE_ACCOUNT")

/** Env vars for the attachments bucket (API: signed URLs; worker: clean-up). */
val STORAGE_REQUIRED_ENV =
    listOf("STORAGE_ENDPOINT", "STORAGE_REGION", "STORAGE_BUCKET", "STORAGE_ACCESS_KEY_ID", "STORAGE_SECRET_ACCESS_KEY")

/** Env vars the API needs. Keep `.env.example` in sync (a test checks it). */
val API_REQUIRED_ENV =
    DATABASE_REQUIRED_ENV + "CORS_ALLOWED_ORIGINS" + FIREBASE_REQUIRED_ENV + STORAGE_REQUIRED_ENV + "CAPTCHA_PROVIDER"

/** Env vars the worker needs. */
val WORKER_REQUIRED_ENV = DATABASE_REQUIRED_ENV + STORAGE_REQUIRED_ENV

fun missingEnv(
    required: List<String>,
    env: Map<String, String>,
): List<String> {
    val usingEmulator = !env["FIREBASE_AUTH_EMULATOR_HOST"].isNullOrBlank()
    return required.filter { env[it].isNullOrBlank() && !(usingEmulator && it == "FIREBASE_SERVICE_ACCOUNT") }
}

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
