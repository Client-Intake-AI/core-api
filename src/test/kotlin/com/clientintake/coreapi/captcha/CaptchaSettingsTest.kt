package com.clientintake.coreapi.captcha

import com.clientintake.coreapi.auth.FirebaseTokenVerifier
import com.clientintake.coreapi.auth.InvalidTokenReason
import com.clientintake.coreapi.auth.TokenCheck
import com.clientintake.coreapi.auth.TokenVerifier
import io.micronaut.context.ApplicationContext
import io.micronaut.context.annotation.Context
import io.micronaut.context.annotation.Replaces
import io.micronaut.context.annotation.Requires
import io.micronaut.context.exceptions.ConfigurationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.URI

class CaptchaSettingsTest {
    private fun settings(
        provider: CaptchaProvider,
        secret: String? = "secret",
    ) = CaptchaSettings(provider, secret, provider.verifyUrl?.let(::URI))

    @Test
    fun `the test provider is refused outside dev and test`() {
        assertEquals(
            listOf("CAPTCHA_PROVIDER=test is allowed only in the dev or test environment"),
            captchaSettingsProblems(settings(CaptchaProvider.TEST), setOf("prod")),
        )
        assertEquals(1, captchaSettingsProblems(settings(CaptchaProvider.TEST), emptySet()).size)
    }

    @Test
    fun `the test provider is allowed in dev and test`() {
        assertEquals(emptyList<String>(), captchaSettingsProblems(settings(CaptchaProvider.TEST, null), setOf("dev")))
        assertEquals(emptyList<String>(), captchaSettingsProblems(settings(CaptchaProvider.TEST, null), setOf("test")))
    }

    @Test
    fun `a real provider needs its secret key`() {
        for (provider in listOf(CaptchaProvider.TURNSTILE, CaptchaProvider.HCAPTCHA, CaptchaProvider.RECAPTCHA)) {
            assertEquals(listOf("CAPTCHA_SECRET is not set"), captchaSettingsProblems(settings(provider, null), setOf("prod")))
            assertEquals(emptyList<String>(), captchaSettingsProblems(settings(provider), setOf("prod")))
        }
    }

    @Test
    fun `provider names are parsed case-insensitively and unknown ones refused`() {
        assertEquals(CaptchaProvider.TURNSTILE, CaptchaProvider.fromConfig(" Turnstile "))
        val error = assertThrows<ConfigurationException> { CaptchaProvider.fromConfig("none") }
        assertEquals("CAPTCHA_PROVIDER must be one of turnstile, hcaptcha, recaptcha, test", error.message)
    }

    @Test
    fun `the secret key never appears in toString`() {
        assertFalse(settings(CaptchaProvider.TURNSTILE, "SECRET-KEY-VALUE").toString().contains("SECRET-KEY-VALUE"))
    }

    @Test
    fun `the service refuses to start in production with the test provider`() {
        val error = assertThrows<Exception> { startProduction("captcha.provider" to "test").close() }

        assertEquals(
            "Invalid CAPTCHA configuration: CAPTCHA_PROVIDER=test is allowed only in the dev or test environment",
            generateSequence<Throwable>(error) { it.cause }.filterIsInstance<ConfigurationException>().first().message,
        )
    }

    @Test
    fun `the service starts in production with a real provider and its secret`() {
        startProduction("captcha.provider" to "turnstile", "captcha.secret" to "secret").use {
            assertEquals(CaptchaProvider.TURNSTILE, it.getBean(CaptchaSettings::class.java).provider)
            assertTrue(it.getBean(CaptchaVerifier::class.java) is SiteVerifyCaptchaVerifier)
        }
    }

    /** A production ("prod") context, with Firebase stubbed out ([NoFirebaseTokenVerifier]) so only CAPTCHA can stop it. */
    private fun startProduction(vararg properties: Pair<String, String>): ApplicationContext =
        ApplicationContext
            .builder()
            .environments("prod")
            .deduceEnvironment(false)
            .properties(
                mapOf(
                    "firebase.project-id" to "demo-x",
                    "datasources.default.url" to "jdbc:postgresql://127.0.0.1:1/none",
                    "datasources.default.username" to "none",
                    "datasources.default.password" to "none",
                    "llm.model" to "vendor/model",
                    "llm.providers" to "SomeProvider",
                    "test.no-firebase" to "true",
                ) + properties,
            ).start()
}

/**
 * Replaces the eager Firebase verifier in [CaptchaSettingsTest]'s production contexts, which have no service account.
 * Eager too: an eager bean is only replaced by another eager one.
 */
@Context
@Replaces(FirebaseTokenVerifier::class)
@Requires(property = "test.no-firebase", value = "true")
class NoFirebaseTokenVerifier : TokenVerifier {
    override fun verify(token: String) = TokenCheck.Invalid(InvalidTokenReason.INVALID)
}
