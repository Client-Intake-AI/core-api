package com.clientintake.coreapi.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class RequiredEnvTest {
    private val fullEnv = API_REQUIRED_ENV.associateWith { "value" }

    @Test
    fun `nothing is missing when every required variable is set`() {
        assertEquals(emptyList<String>(), missingEnv(API_REQUIRED_ENV, fullEnv))
    }

    @Test
    fun `unset and blank variables are reported as missing`() {
        val env = fullEnv - "DATABASE_URL" + ("CORS_ALLOWED_ORIGINS" to " ")

        assertEquals(listOf("DATABASE_URL", "CORS_ALLOWED_ORIGINS"), missingEnv(API_REQUIRED_ENV, env))
    }

    @Test
    fun `worker does not need the CORS origins`() {
        assertEquals(emptyList<String>(), missingEnv(WORKER_REQUIRED_ENV, fullEnv - "CORS_ALLOWED_ORIGINS"))
    }

    @Test
    fun `api needs the firebase project and service account`() {
        assertEquals(
            listOf("FIREBASE_PROJECT_ID", "FIREBASE_SERVICE_ACCOUNT"),
            missingEnv(API_REQUIRED_ENV, fullEnv - "FIREBASE_PROJECT_ID" - "FIREBASE_SERVICE_ACCOUNT"),
        )
    }

    @Test
    fun `the service account is optional only when the auth emulator is used`() {
        val env = fullEnv - "FIREBASE_SERVICE_ACCOUNT" + ("FIREBASE_AUTH_EMULATOR_HOST" to "localhost:9099")

        assertEquals(emptyList<String>(), missingEnv(API_REQUIRED_ENV, env))
    }

    @Test
    fun `message names each missing variable and points to env example`() {
        assertEquals(
            "Missing required environment variables: DATABASE_URL, DATABASE_PASSWORD. See .env.example.",
            missingEnvMessage(listOf("DATABASE_URL", "DATABASE_PASSWORD")),
        )
    }

    @Test
    fun `env example lists every variable the config reads`() {
        val documented =
            File(".env.example")
                .readLines()
                .map { it.removePrefix("#").trim() }
                .filter { it.contains('=') }
                .map { it.substringBefore('=').trim() }
                .toSet()
        val placeholders =
            Regex("""\$\{([A-Z0-9_]+)""")
                .findAll(File("src/main/resources/application.properties").readText())
                .map { it.groupValues[1] }
                .toSet()

        val used = placeholders + API_REQUIRED_ENV + WORKER_REQUIRED_ENV
        assertTrue(documented.containsAll(used), "Not in .env.example: ${used - documented}")
    }
}
