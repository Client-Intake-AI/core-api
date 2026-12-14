package com.clientintake.coreapi.ratelimit

import com.clientintake.coreapi.error.errorResponse
import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import io.github.bucket4j.Bandwidth
import io.github.bucket4j.Bucket
import io.micronaut.context.annotation.ConfigurationInject
import io.micronaut.context.annotation.EachProperty
import io.micronaut.context.annotation.Parameter
import io.micronaut.context.annotation.Value
import io.micronaut.context.exceptions.ConfigurationException
import io.micronaut.core.order.Ordered
import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.annotation.RequestFilter
import io.micronaut.http.annotation.ServerFilter
import io.micronaut.http.filter.ServerFilterPhase
import io.micronaut.web.router.RouteAttributes
import io.micronaut.web.router.UriRouteMatch
import org.slf4j.LoggerFactory
import java.time.Duration

/** Paths under this prefix are anonymous and rate limited per client IP. */
private const val PUBLIC_PREFIX = "/public/"

/** Client IPs tracked at once, per instance. Beyond it the least recently seen are dropped (their limit resets). */
private const val MAX_TRACKED_CLIENTS = 100_000L

private const val NANOS_PER_SECOND = 1_000_000_000L

/** A route's own limit (`rate-limit.routes.<name>.*`): [limit] requests per [period] per client IP. */
@EachProperty("rate-limit.routes")
class RouteRateLimit
    @ConfigurationInject
    constructor(
        @param:Parameter val name: String,
        /** The route as declared, e.g. `/public/intake` (all methods). Routes outside `/public/` are limited only if listed. */
        val path: String,
        val limit: Long,
        val period: Duration,
    )

private data class Rule(
    val name: String,
    val limit: Long,
    val period: Duration,
) {
    fun newBucket(): Bucket =
        Bucket
            .builder()
            .addLimit(
                Bandwidth
                    .builder()
                    .capacity(limit)
                    .refillGreedy(limit, period)
                    .build(),
            ).build()
}

private data class BucketKey(
    val rule: String,
    val clientIp: String,
)

/**
 * Per-IP rate limits on every route under `/public/` (PRI-22, LLD §8.1), and on any other route listed under
 * `rate-limit.routes` (`/auth/register`, PRI-62). Each listed route has its own limit; any other public path (including
 * unknown ones) shares `rate-limit.default`. Over the limit: 429 `RATE_LIMITED` with `Retry-After` in seconds. Firm
 * routes are never limited here.
 *
 * Buckets live in memory, so each API instance limits on its own. The route is the one the router matched, not the
 * raw path, so other spellings that reach a route (`//public/intake`, `/public/intake/`) share its limit.
 *
 * Runs after the CORS filter (so a 429 still carries CORS headers) and before security. Logs the rule name only:
 * never the client's IP.
 */
@ServerFilter(ServerFilter.MATCH_ALL_PATTERN)
class PublicRateLimitFilter(
    routes: List<RouteRateLimit>,
    @Value("\${rate-limit.default.limit}") defaultLimit: Long,
    @Value("\${rate-limit.default.period}") defaultPeriod: Duration,
    private val clientIp: ClientIpResolver,
) : Ordered {
    private val log = LoggerFactory.getLogger(PublicRateLimitFilter::class.java)
    private val defaultRule = Rule("default", defaultLimit, defaultPeriod)
    private val rulesByPath = routes.associate { it.path.trimEnd('/') to Rule(it.name, it.limit, it.period) }

    // A bucket idle for its whole period is full again, so dropping it after the longest period changes nothing.
    private val buckets: Cache<BucketKey, Bucket> =
        Caffeine
            .newBuilder()
            .expireAfterAccess((rulesByPath.values + defaultRule).maxOf { it.period })
            .maximumSize(MAX_TRACKED_CLIENTS)
            .build()

    init {
        for (rule in rulesByPath.values + defaultRule) {
            if (rule.limit < 1 || rule.period <= Duration.ZERO) {
                throw ConfigurationException("Rate limit ${rule.name}: limit and period must be positive")
            }
        }
    }

    override fun getOrder() = ServerFilterPhase.SECURITY.before()

    @RequestFilter
    fun limit(request: HttpRequest<*>): HttpResponse<*>? {
        val route = (routeTemplate(request) ?: request.path).trimEnd('/')
        if (!route.startsWith(PUBLIC_PREFIX) && route !in rulesByPath) return null
        val rule = rulesByPath[route] ?: defaultRule
        val bucket = buckets.get(BucketKey(rule.name, clientIp.resolve(request))) { rule.newBucket() }
        val probe = bucket.tryConsumeAndReturnRemaining(1)
        if (probe.isConsumed) return null

        val retryAfterSeconds = maxOf(1, (probe.nanosToWaitForRefill + NANOS_PER_SECOND - 1) / NANOS_PER_SECOND)
        log.atInfo().addKeyValue("rule", rule.name).log("rate limited")
        return errorResponse(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "Too many requests. Please try again later")
            .header(HttpHeaders.RETRY_AFTER, retryAfterSeconds.toString())
    }

    /** The matched route's template, e.g. `/public/intake`. Null when no route matched (404, 405). */
    private fun routeTemplate(request: HttpRequest<*>): String? {
        val match = RouteAttributes.getRouteMatch(request).orElse(null) as? UriRouteMatch<*, *>
        return match?.routeInfo?.uriMatchTemplate?.toPathString()
    }
}
