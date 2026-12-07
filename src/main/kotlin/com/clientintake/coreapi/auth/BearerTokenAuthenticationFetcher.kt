package com.clientintake.coreapi.auth

import com.clientintake.coreapi.db.jooq.tables.references.APP_USER
import com.clientintake.coreapi.logging.requestId
import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpRequest
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.security.authentication.Authentication
import io.micronaut.security.filters.AuthenticationFetcher
import jakarta.inject.Named
import jakarta.inject.Singleton
import org.jooq.DSLContext
import org.reactivestreams.Publisher
import org.slf4j.LoggerFactory
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.util.concurrent.ExecutorService

private val BEARER = Regex("^Bearer\\s+(\\S+)$", RegexOption.IGNORE_CASE)

/** The token from `Authorization: Bearer <token>`, or null when the header is missing or malformed. */
internal fun bearerToken(request: HttpRequest<*>): String? =
    request.headers[HttpHeaders.AUTHORIZATION]?.trim()?.let { BEARER.matchEntire(it)?.groupValues?.get(1) }

/**
 * Turns a Firebase ID token into a [CurrentUser]. Emits nothing (so secured routes return 401) when the token is
 * missing, malformed, expired, revoked, or for a uid with no active local user. Logs only the reason: never the
 * token, its claims, or the user's email.
 *
 * Token verification and the user lookup block (network, database), so they run on the blocking executor.
 */
@Singleton
class BearerTokenAuthenticationFetcher(
    private val verifier: TokenVerifier,
    private val dsl: DSLContext,
    @Named(TaskExecutors.BLOCKING) executor: ExecutorService,
) : AuthenticationFetcher<HttpRequest<*>> {
    private val log = LoggerFactory.getLogger(BearerTokenAuthenticationFetcher::class.java)
    private val scheduler = Schedulers.fromExecutorService(executor)

    override fun fetchAuthentication(request: HttpRequest<*>): Publisher<Authentication> {
        val token = bearerToken(request) ?: return Mono.empty()
        return Mono.fromCallable<Authentication> { authenticate(token, request) }.subscribeOn(scheduler)
    }

    private fun authenticate(
        token: String,
        request: HttpRequest<*>,
    ): CurrentUser? =
        when (val check = verifier.verify(token)) {
            is TokenCheck.Invalid -> rejected(request, check.reason.name)
            is TokenCheck.Valid -> activeUser(check.uid) ?: rejected(request, "NO_ACTIVE_USER")
        }

    private fun activeUser(uid: String): CurrentUser? =
        dsl
            .select(APP_USER.ID, APP_USER.FIRM_ID, APP_USER.ROLE, APP_USER.LSO_NUMBER)
            .from(APP_USER)
            .where(APP_USER.FIREBASE_UID.eq(uid))
            .and(APP_USER.DISABLED_AT.isNull)
            .fetchOne { CurrentUser(it.value1()!!, it.value2()!!, it.value3()!!, it.value4()) }

    private fun rejected(
        request: HttpRequest<*>,
        reason: String,
    ): CurrentUser? {
        log
            .atInfo()
            .addKeyValue("requestId", request.requestId())
            .addKeyValue("reason", reason)
            .log("Bearer token rejected")
        return null
    }
}
