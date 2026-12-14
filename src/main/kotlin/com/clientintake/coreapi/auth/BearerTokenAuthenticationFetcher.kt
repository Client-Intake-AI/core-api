package com.clientintake.coreapi.auth

import com.clientintake.coreapi.db.jooq.enums.UserStatus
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
 * Set on a request whose token is genuine but whose account is still `pending` (registered, not yet approved). The
 * request stays unauthenticated; [AuthorizationErrorHandler] answers it with 403 `ACCOUNT_PENDING` instead of 401.
 */
internal const val ACCOUNT_PENDING_ATTRIBUTE = "core-api.account-pending"

/**
 * Turns a Firebase ID token into a [CurrentUser]. Emits nothing (so secured routes return 401) when the token is
 * missing, malformed, expired, revoked, for an unverified email, or for a uid with no active local user. Logs only the
 * reason: never the token, its claims, or the user's email.
 *
 * Only `active` users get a [CurrentUser]: a `pending` or `rejected` user (self sign-up, PRI-62) never reaches a firm
 * endpoint. A pending user's request is marked with [ACCOUNT_PENDING_ATTRIBUTE], whether or not their email is verified:
 * it tells the account's own holder that it awaits approval, and grants nothing.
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
    ): CurrentUser? {
        val check = verifier.verify(token)
        if (check is TokenCheck.Invalid) return rejected(request, check.reason.name)
        check as TokenCheck.Valid
        val account =
            dsl
                .select(APP_USER.ID, APP_USER.FIRM_ID, APP_USER.ROLE, APP_USER.LSO_NUMBER, APP_USER.STATUS)
                .from(APP_USER)
                .where(APP_USER.FIREBASE_UID.eq(check.uid))
                .and(APP_USER.DISABLED_AT.isNull)
                .fetchOne()
        return when {
            account?.value5() == UserStatus.ACTIVE && check.emailVerified ->
                // Active users always have a role (app_user_active_has_role).
                CurrentUser(account.value1()!!, account.value2()!!, account.value3()!!, account.value4())
            account?.value5() == UserStatus.ACTIVE -> rejected(request, InvalidTokenReason.EMAIL_NOT_VERIFIED.name)
            else -> {
                if (account?.value5() == UserStatus.PENDING) request.setAttribute(ACCOUNT_PENDING_ATTRIBUTE, true)
                rejected(request, "NO_ACTIVE_USER")
            }
        }
    }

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
