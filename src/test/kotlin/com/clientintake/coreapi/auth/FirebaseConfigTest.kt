package com.clientintake.coreapi.auth

import io.micronaut.context.ApplicationContext
import io.micronaut.context.exceptions.ConfigurationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.Base64

class FirebaseConfigTest {
    @Test
    fun `missing service account fails fast`() {
        val error = assertThrows<ConfigurationException> { initFirebase("demo-x", null, null, appName = "missing") }

        assertEquals("FIREBASE_SERVICE_ACCOUNT is not set", error.message)
    }

    @Test
    fun `an invalid service account fails without echoing its value`() {
        val secret = Base64.getEncoder().encodeToString("""{"private_key":"SECRET-KEY-MATERIAL"}""".toByteArray())

        val error = assertThrows<ConfigurationException> { initFirebase("demo-x", secret, null, appName = "invalid") }

        assertFalse(error.message!!.contains(secret))
        assertFalse(error.message!!.contains("SECRET"))
    }

    @Test
    fun `the API refuses to start in production without a service account`() {
        // Not the test environment, so the fake verifier is absent and the real one starts eagerly.
        val error =
            assertThrows<Exception> {
                ApplicationContext
                    .builder()
                    .environments("prod")
                    .deduceEnvironment(false)
                    .properties(
                        mapOf(
                            "firebase.project-id" to "demo-x",
                            "datasources.default.url" to "jdbc:postgresql://127.0.0.1:1/none",
                            // A valid production LLM config, so only Firebase can stop the start.
                            "llm.model" to "vendor/model",
                            "llm.providers" to "SomeProvider",
                            "captcha.provider" to "turnstile",
                            "captcha.secret" to "captcha-secret",
                        ),
                    ).start()
                    .close()
            }

        assertEquals(
            "FIREBASE_SERVICE_ACCOUNT is not set",
            generateSequence<Throwable>(error) { it.cause }.filterIsInstance<ConfigurationException>().first().message,
        )
    }
}
