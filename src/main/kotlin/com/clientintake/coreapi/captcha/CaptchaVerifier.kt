package com.clientintake.coreapi.captcha

import com.clientintake.coreapi.error.ApiException
import io.micronaut.context.annotation.Requires
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpStatus
import io.micronaut.http.MediaType
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.http.client.exceptions.HttpClientResponseException
import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

/** The header carrying the CAPTCHA token on `POST /public/intake` and `POST /public/attachments`. */
const val CAPTCHA_HEADER = "X-Captcha-Token"

/** The only token the test provider accepts. For local runs and tests; the provider is refused in production. */
const val TEST_CAPTCHA_TOKEN = "test-captcha-pass"

/** Longest token sent to a provider (Turnstile's limit). Longer ones are refused without a call. */
private const val MAX_TOKEN_LENGTH = 2048

/** The provider couldn't give a verdict (down, timed out, misconfigured). Requests fail closed. */
class CaptchaUnavailableException : RuntimeException("CAPTCHA provider unavailable")

/** Checks a CAPTCHA token with the provider. One implementation per [CaptchaProvider] kind. */
interface CaptchaVerifier {
    /** True when the provider accepts [token]. Throws [CaptchaUnavailableException] when it can't say. */
    fun verify(token: String): Boolean
}

/** Accepts [TEST_CAPTCHA_TOKEN] only. Startup fails if it is configured outside dev and test (`CaptchaSettings`). */
@Singleton
@Requires(property = "captcha.provider", value = "test")
class TestCaptchaVerifier : CaptchaVerifier {
    override fun verify(token: String) = token == TEST_CAPTCHA_TOKEN
}

/**
 * Turnstile, hCaptcha, and reCAPTCHA (v2) through their common `siteverify` API: a form POST of `secret` and
 * `response`, answered with `{ "success": bool, "error-codes": [...] }`. Only the token is sent: not the client's IP.
 * Timeouts are the `captcha` HTTP client's (`CAPTCHA_TIMEOUT`).
 *
 * Logs the provider, the HTTP status, and the exception class when it can't get a verdict. Never the token.
 */
@Singleton
@Requires(property = "captcha.provider", notEquals = "test")
class SiteVerifyCaptchaVerifier(
    private val settings: CaptchaSettings,
    @param:Client(id = "captcha") private val httpClient: HttpClient,
    private val jsonMapper: JsonMapper,
) : CaptchaVerifier {
    private val log = LoggerFactory.getLogger(SiteVerifyCaptchaVerifier::class.java)

    override fun verify(token: String): Boolean {
        val request =
            HttpRequest
                .POST(settings.verifyUrl!!, mapOf("secret" to settings.secret, "response" to token))
                .contentType(MediaType.APPLICATION_FORM_URLENCODED_TYPE)
                .accept(MediaType.APPLICATION_JSON_TYPE)
        val body =
            try {
                httpClient.toBlocking().retrieve(request, String::class.java)
            } catch (e: Exception) {
                unavailable(e.javaClass.name, (e as? HttpClientResponseException)?.code())
            }
        val reply =
            try {
                jsonMapper.readValue(body, JsonNode::class.java)
            } catch (e: Exception) {
                unavailable(e.javaClass.name, null)
            }
        val success = reply?.get("success")
        if (success == null || !success.isBoolean) unavailable("MissingSuccessField", null)
        if (success.booleanValue) return true
        // Our secret is wrong: not the client's fault, and no token can pass until it's fixed.
        val errorCodes =
            reply
                .get("error-codes")
                ?.values()
                ?.filter { it.isString }
                ?.map { it.stringValue }
                .orEmpty()
        val secretErrors = errorCodes.filter { it in SECRET_ERROR_CODES }
        if (secretErrors.isNotEmpty()) unavailable("SecretRejected", null, secretErrors)
        return false
    }

    private fun unavailable(
        cause: String,
        status: Int?,
        errorCodes: List<String> = emptyList(),
    ): Nothing {
        log
            .atError()
            .addKeyValue("provider", settings.provider.configName)
            .addKeyValue("status", status)
            .addKeyValue("cause", cause)
            .addKeyValue("errorCodes", errorCodes.ifEmpty { null })
            .log("captcha verification unavailable")
        throw CaptchaUnavailableException()
    }

    private companion object {
        /** Error codes, shared by the three providers, that mean the secret key is missing or wrong. */
        val SECRET_ERROR_CODES = setOf("missing-input-secret", "invalid-input-secret")
    }
}

/** Every public write that creates something calls [require] first, before validating or storing anything. */
@Singleton
class CaptchaCheck(
    private val verifier: CaptchaVerifier,
) {
    /**
     * Returns when [token] is valid. Otherwise throws 422 `CAPTCHA_REQUIRED` (missing), 422 `CAPTCHA_INVALID`
     * (refused, expired, or already used), or 503 `CAPTCHA_UNAVAILABLE` (the provider can't answer: fail closed).
     */
    fun require(token: String?) {
        if (token.isNullOrBlank()) {
            throw ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "CAPTCHA_REQUIRED", "A CAPTCHA token is required")
        }
        val valid =
            try {
                token.length <= MAX_TOKEN_LENGTH && verifier.verify(token)
            } catch (e: CaptchaUnavailableException) {
                throw ApiException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "CAPTCHA_UNAVAILABLE",
                    "The CAPTCHA could not be checked. Please try again later",
                )
            }
        if (!valid) {
            throw ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY,
                "CAPTCHA_INVALID",
                "The CAPTCHA token is invalid or expired. Complete the CAPTCHA again",
            )
        }
    }
}
