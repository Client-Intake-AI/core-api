package com.clientintake.coreapi.captcha

import io.micronaut.context.annotation.Context
import io.micronaut.context.annotation.Factory
import io.micronaut.context.annotation.Requires
import io.micronaut.context.annotation.Value
import io.micronaut.context.env.Environment
import io.micronaut.context.exceptions.ConfigurationException
import java.net.URI

/**
 * Who checks CAPTCHA tokens (`CAPTCHA_PROVIDER`). The provider is an open decision (LLD §5), so the three candidates
 * are supported: they share the same `siteverify` protocol. [TEST] accepts only [TEST_CAPTCHA_TOKEN] and is refused
 * outside the dev and test environments.
 */
enum class CaptchaProvider(
    val configName: String,
    /** The provider's siteverify endpoint; null for [TEST]. */
    val verifyUrl: String?,
) {
    TURNSTILE("turnstile", "https://challenges.cloudflare.com/turnstile/v0/siteverify"),
    HCAPTCHA("hcaptcha", "https://api.hcaptcha.com/siteverify"),
    RECAPTCHA("recaptcha", "https://www.google.com/recaptcha/api/siteverify"),
    TEST("test", null),
    ;

    companion object {
        fun fromConfig(name: String): CaptchaProvider =
            entries.firstOrNull { it.configName == name.trim().lowercase() }
                ?: throw ConfigurationException(
                    "CAPTCHA_PROVIDER must be one of ${entries.joinToString(", ") { it.configName }}",
                )
    }
}

data class CaptchaSettings(
    val provider: CaptchaProvider,
    /** The provider's secret key. Not used by [CaptchaProvider.TEST]. */
    val secret: String?,
    /** Where tokens are verified: `CAPTCHA_VERIFY_URL` if set, else the provider's endpoint. */
    val verifyUrl: URI?,
) {
    // The secret key must never reach logs or exception messages.
    override fun toString() = "CaptchaSettings(provider=$provider, verifyUrl=$verifyUrl)"
}

/** Why [settings] can't be used in the [activeEnvironments]; empty when they can. */
fun captchaSettingsProblems(
    settings: CaptchaSettings,
    activeEnvironments: Set<String>,
): List<String> =
    buildList {
        if (settings.provider == CaptchaProvider.TEST) {
            // The test provider accepts a well-known token: in production it would switch bot protection off.
            if (activeEnvironments.none { it == "dev" || it == "test" }) {
                add("CAPTCHA_PROVIDER=test is allowed only in the dev or test environment")
            }
        } else if (settings.secret.isNullOrBlank()) {
            add("CAPTCHA_SECRET is not set")
        }
    }

@Factory
@Requires(notEnv = ["worker"]) // The worker serves no HTTP.
class CaptchaSettingsFactory {
    /** Eager, so the API refuses to start (rather than refusing every intake) when misconfigured. */
    @Context
    fun captchaSettings(
        @Value("\${captcha.provider}") provider: String,
        @Value("\${captcha.secret:}") secret: String,
        @Value("\${captcha.verify-url:}") verifyUrl: String,
        environment: Environment,
    ): CaptchaSettings {
        val parsed = CaptchaProvider.fromConfig(provider)
        val settings =
            CaptchaSettings(
                provider = parsed,
                secret = secret.trim().ifEmpty { null },
                verifyUrl = (verifyUrl.trim().ifEmpty { null } ?: parsed.verifyUrl)?.let(::URI),
            )
        val problems = captchaSettingsProblems(settings, environment.activeNames)
        if (problems.isNotEmpty()) throw ConfigurationException("Invalid CAPTCHA configuration: ${problems.joinToString("; ")}")
        return settings
    }
}
