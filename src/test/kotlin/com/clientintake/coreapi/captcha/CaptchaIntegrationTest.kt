package com.clientintake.coreapi.captcha

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clientintake.coreapi.db.jooq.tables.references.ATTACHMENT
import com.clientintake.coreapi.db.jooq.tables.references.JOB
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.db.migrate
import com.clientintake.coreapi.db.seedP0Firm
import com.clientintake.coreapi.intake.IntakePayloads
import com.clientintake.coreapi.support.FakeCaptchaServer
import com.clientintake.coreapi.support.TestResponse
import com.clientintake.coreapi.support.connect
import com.clientintake.coreapi.support.postgresContainer
import com.clientintake.coreapi.support.send
import io.micronaut.http.HttpRequest
import io.micronaut.http.MediaType
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.slf4j.LoggerFactory

/**
 * CAPTCHA on the public endpoints over HTTP, with the real siteverify client against [FakeCaptchaServer] and a real
 * database, so "nothing stored" is checked where it would be stored.
 */
@Tag("integration")
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CaptchaIntegrationTest : TestPropertyProvider {
    private val postgres = postgresContainer()
    private val captchaServer = FakeCaptchaServer()

    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    @Inject
    lateinit var dsl: DSLContext

    override fun getProperties(): Map<String, String> {
        postgres.start()
        postgres.connect().use { connection ->
            migrate(connection)
            seedP0Firm(connection, "Test Firm")
        }
        return mapOf(
            "datasources.default.url" to postgres.jdbcUrl,
            "datasources.default.username" to postgres.username,
            "datasources.default.password" to postgres.password,
            "captcha.provider" to "turnstile",
            "captcha.secret" to FakeCaptchaServer.SECRET,
            "captcha.verify-url" to captchaServer.verifyUrl,
        )
    }

    @AfterAll
    fun stop() {
        captchaServer.close()
        postgres.stop()
    }

    private fun intake(token: String?): TestResponse =
        client.send(
            HttpRequest
                .POST("/public/intake", IntakePayloads.toJson(IntakePayloads.request()))
                .contentType(MediaType.APPLICATION_JSON_TYPE)
                .apply { if (token != null) header(CAPTCHA_HEADER, token) },
        )

    private fun upload(token: String?): TestResponse =
        client.send(
            HttpRequest
                .POST("/public/attachments", mapOf("filename" to "scan.pdf", "mimeType" to "application/pdf", "size" to 10))
                .contentType(MediaType.APPLICATION_JSON_TYPE)
                .apply { if (token != null) header(CAPTCHA_HEADER, token) },
        )

    /** Rows in every table a public request writes to. */
    private fun stored() = listOf(dsl.fetchCount(SUBMISSION), dsl.fetchCount(JOB), dsl.fetchCount(ATTACHMENT))

    private fun assertError(
        status: Int,
        code: String,
        response: TestResponse,
    ) {
        assertEquals(status, response.status, response.body)
        assertEquals(code, Regex(""""code":"([A-Z_]+)"""").find(response.body)?.groupValues?.get(1), response.body)
    }

    @Test
    fun `a missing CAPTCHA token is refused and nothing is stored`() {
        val before = stored()

        assertError(422, "CAPTCHA_REQUIRED", intake(null))
        assertError(422, "CAPTCHA_REQUIRED", intake(""))
        assertError(422, "CAPTCHA_REQUIRED", upload(null))
        assertEquals(before, stored())
    }

    @Test
    fun `an invalid CAPTCHA token is refused and nothing is stored`() {
        val before = stored()

        assertError(422, "CAPTCHA_INVALID", intake("forged-token"))
        assertError(422, "CAPTCHA_INVALID", upload("forged-token"))
        assertError(422, "CAPTCHA_INVALID", intake("x".repeat(2049))) // too long to send to the provider
        assertEquals(before, stored())
    }

    @Test
    fun `the CAPTCHA is checked before the form is validated`() {
        val response =
            client.send(
                HttpRequest
                    .POST("/public/intake", "{}")
                    .contentType(MediaType.APPLICATION_JSON_TYPE)
                    .header(CAPTCHA_HEADER, "forged-token"),
            )

        assertError(422, "CAPTCHA_INVALID", response)
    }

    @Test
    fun `a valid CAPTCHA token lets the request through`() {
        val (submissions, jobs, attachments) = stored()

        assertEquals(201, intake(FakeCaptchaServer.GOOD).status)
        assertEquals(201, upload(FakeCaptchaServer.GOOD).status)
        // One submission with its conflict check; one attachment with its clean-up job.
        assertEquals(listOf(submissions + 1, jobs + 2, attachments + 1), stored())
    }

    @Test
    fun `when the provider is down the request fails closed, nothing is stored, and no client data is logged`() {
        val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        root.addAppender(appender)
        try {
            val before = stored()

            assertError(503, "CAPTCHA_UNAVAILABLE", intake(FakeCaptchaServer.DOWN))
            assertError(503, "CAPTCHA_UNAVAILABLE", upload(FakeCaptchaServer.DOWN))
            assertEquals(before, stored())

            val text = appender.list.map { "${it.formattedMessage} ${it.keyValuePairs.orEmpty()} ${it.throwableProxy?.message}" }
            assertTrue(text.any { it.contains("captcha verification unavailable") }, text.toString())
            for (secret in listOf(IntakePayloads.CLIENT_NAME, IntakePayloads.CLIENT_EMAIL, "scan.pdf", FakeCaptchaServer.DOWN)) {
                text.forEach { assertFalse(it.contains(secret), "Client data ($secret) in log: $it") }
            }
        } finally {
            root.detachAppender(appender)
        }
    }
}
