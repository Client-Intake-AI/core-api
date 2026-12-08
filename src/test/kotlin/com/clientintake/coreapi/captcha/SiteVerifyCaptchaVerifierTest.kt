package com.clientintake.coreapi.captcha

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clientintake.coreapi.support.FakeCaptchaServer
import io.micronaut.context.ApplicationContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory

/** The real siteverify client, wired from config, against [FakeCaptchaServer]. */
class SiteVerifyCaptchaVerifierTest {
    private val server = FakeCaptchaServer()
    private var context: ApplicationContext? = null

    @AfterEach
    fun close() {
        context?.close()
        server.close()
    }

    private fun verifier(verifyUrl: String = server.verifyUrl): CaptchaVerifier {
        val started =
            ApplicationContext
                .builder()
                .environments("test")
                .deduceEnvironment(false)
                .properties(
                    mapOf(
                        "captcha.provider" to "turnstile",
                        "captcha.secret" to FakeCaptchaServer.SECRET,
                        "captcha.verify-url" to verifyUrl,
                        "micronaut.http.services.captcha.read-timeout" to "2s",
                    ),
                ).start()
        context = started
        return started.getBean(CaptchaVerifier::class.java)
    }

    @Test
    fun `a token the provider accepts is valid, and the secret and token are posted as a form`() {
        assertTrue(verifier().verify(FakeCaptchaServer.GOOD))

        assertEquals(listOf(mapOf("secret" to FakeCaptchaServer.SECRET, "response" to FakeCaptchaServer.GOOD)), server.requests)
    }

    @Test
    fun `a token the provider refuses is invalid`() {
        assertFalse(verifier().verify("forged-token"))
    }

    @Test
    fun `a provider error is unavailable, not invalid`() {
        val verifier = verifier()
        assertThrows<CaptchaUnavailableException> { verifier.verify(FakeCaptchaServer.DOWN) }
        assertThrows<CaptchaUnavailableException> { verifier.verify(FakeCaptchaServer.MALFORMED) }
    }

    @Test
    fun `an unreachable provider is unavailable`() {
        assertThrows<CaptchaUnavailableException> { verifier("http://127.0.0.1:1/siteverify").verify(FakeCaptchaServer.GOOD) }
    }

    @Test
    fun `a rejected secret key is unavailable, so no token passes until it is fixed`() {
        assertThrows<CaptchaUnavailableException> { verifier().verify(FakeCaptchaServer.WRONG_SECRET) }
    }

    @Test
    fun `failures are logged with the provider and cause, never the token or the secret`() {
        val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        root.addAppender(appender)
        try {
            val verifier = verifier()
            for (token in listOf(FakeCaptchaServer.DOWN, FakeCaptchaServer.WRONG_SECRET, FakeCaptchaServer.MALFORMED)) {
                assertThrows<CaptchaUnavailableException> { verifier.verify(token) }
            }

            val lines =
                appender.list
                    .filter { it.loggerName == SiteVerifyCaptchaVerifier::class.java.name }
                    .map { "${it.formattedMessage} ${it.keyValuePairs.orEmpty()} ${it.throwableProxy?.message}" }
            assertEquals(3, lines.size, lines.toString())
            assertTrue(lines.all { it.contains("provider=\"turnstile\"") }, lines.toString())
            assertTrue(lines.any { it.contains("invalid-input-secret") }, lines.toString())
            for (line in lines) {
                assertFalse(line.contains("token-"), line)
                assertFalse(line.contains(FakeCaptchaServer.SECRET), line)
            }
        } finally {
            root.detachAppender(appender)
        }
    }
}
