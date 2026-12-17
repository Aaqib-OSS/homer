package homer.app

import homer.app.auth.SESSION_PRINCIPAL_PREFIX
import homer.app.auth.SessionLimitVerifier
import homer.app.models.AppConfig
import homer.app.models.AuthConfig
import homer.app.models.RunnerConfig
import homer.app.models.flattenAuthSchemes
import homer.app.routes.matchRunnerDomain
import homer.app.routes.runnerBearerToken
import homer.app.runners.external.RunnerProtocol
import io.ktor.http.HttpMethod
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.plugins.ratelimit.RateLimit
import io.ktor.server.plugins.ratelimit.RateLimitConfig
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.RateLimiter
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import kotlin.time.Duration.Companion.seconds

// Kubernetes probe endpoints (`/api/v1/livez`, `/api/v1/readyz`), exempt from the server-wide
// limiter. Exact-match only — `/health`, `/heartbeat` and the stream/runner paths keep their ceiling.
internal fun isProbePath(path: String): Boolean = path == "/api/v1/livez" || path == "/api/v1/readyz"

// Request keys for the global limiter: four constants plus one key per configured domain, configured
// principal and live run, so it caches a bounded set of limiter instances (ADR-0047 rule 4). See ADR-0014.
internal const val PROBE_LIMIT_KEY = "probe"
internal const val LOGIN_LIMIT_KEY = "login"
internal const val GLOBAL_LIMIT_KEY = "global"
internal const val RUNNER_UNVERIFIED_LIMIT_KEY = "runner-unverified"

/** A verified runner-protocol request's key: the domain alias only, never the token (Ktor logs keys at trace). */
internal data class RunnerDomainLimitKey(
    val alias: String,
)

/** A verified operator request's key: the configured principal's name only, never the credential (ADR-0014). */
internal data class PrincipalLimitKey(
    val name: String,
)

/** A verified callback request's key: the live run's id only, never the token (Ktor logs keys at trace). */
internal data class RunLimitKey(
    val processId: Int,
)

/** A configured domain's alias and token, as the global limiter's key function matches them. */
internal class RunnerDomainToken(
    val alias: String,
    val token: String,
)

/** A configured operator principal's name and bearer token, as the global limiter's key function matches them. */
internal class PrincipalToken(
    val name: String,
    val token: String,
)

/**
 * The credentials the global limiter keys a request on, read before authentication runs, and the configured
 * identities [configureRateLimiting] builds once to verify them against. A key is chosen only after a credential
 * verifies, so an unverifiable one falls to [GLOBAL_LIMIT_KEY] (ADR-0014).
 */
internal class GlobalLimitCredentials(
    /** The presented `Authorization: Bearer` token, or null. */
    val bearerToken: String? = null,
    /** The presented callback token — `X-Homer-Callback-Token`, else the bearer one — or null. */
    val callbackToken: String? = null,
    /** The presented session cookie's value, or null. */
    val sessionCookie: String? = null,
    /** The configured operator principals, by bearer token. */
    val principals: List<PrincipalToken> = emptyList(),
    /** The configured password scheme's session verifier, or null when no password scheme is configured. */
    val sessionLimit: SessionLimitVerifier? = null,
    /** A callback token to the id of the live run it verifies to, or null. */
    val callbackProcess: (String) -> Int? = { null },
)

// Requests one claim slot may make per minute: an idle slot long-polls twice a minute, the rest is
// headroom for ops and output chunks. See ADR-0014 (2026-09-30 amendment).
internal const val RUNNER_SLOT_REQUESTS_PER_MINUTE = 1000

/** A domain's bucket per minute: every slot it may run at once, saturating at `Int.MAX_VALUE`. */
internal fun runnerDomainRateLimit(domain: RunnerConfig.External): Int =
    (domain.maxInstances.toLong() * domain.maxConcurrencyPerInstance)
        .coerceAtMost(Int.MAX_VALUE.toLong())
        .times(RUNNER_SLOT_REQUESTS_PER_MINUTE)
        .coerceAtMost(Int.MAX_VALUE.toLong())
        .toInt()

private const val RUNNER_PROTOCOL_PREFIX = "/api/v1/runner/"
private const val LOGIN_PATH = "/api/v1/auth/login"

// The global limiter's key: probes exempt; a mounted login POST and an unverified runner request to one
// aggregate bucket each; a verified domain, operator or live-run credential to its own (ADR-0014, CWE-770).
internal fun globalRateLimitKey(
    method: HttpMethod,
    path: String,
    runnerToken: String?,
    runnerDomains: List<RunnerDomainToken>,
    loginMounted: Boolean,
    credentials: GlobalLimitCredentials = GlobalLimitCredentials(),
): Any =
    when {
        isProbePath(path) -> {
            PROBE_LIMIT_KEY
        }

        loginMounted && method == HttpMethod.Post && path == LOGIN_PATH -> {
            LOGIN_LIMIT_KEY
        }

        path.startsWith(RUNNER_PROTOCOL_PREFIX) -> {
            matchRunnerDomain(runnerDomains, runnerToken) { it.token }?.let { RunnerDomainLimitKey(it.alias) }
                ?: RUNNER_UNVERIFIED_LIMIT_KEY
        }

        else -> {
            credentials.verifiedKey() ?: GLOBAL_LIMIT_KEY
        }
    }

// The key a verified credential earns, or null for the shared bucket: verification runs before any key is
// chosen, in `callbackWhoamiRoutes`' order — callback token, then bearer principal, then session (ADR-0014).
private fun GlobalLimitCredentials.verifiedKey(): Any? {
    callbackToken?.takeIf { it.isNotEmpty() }?.let(callbackProcess)?.let { return RunLimitKey(it) }
    matchRunnerDomain(principals, bearerToken) { it.token }?.let { return PrincipalLimitKey(it.name) }
    sessionLimit?.sessionLimitUser(sessionCookie)?.let { return PrincipalLimitKey(SESSION_PRINCIPAL_PREFIX + it) }
    return null
}

// The caller identity the `perCaller` limiter keys on, shared with the per-caller SSE stream cap:
// the authenticated principal's name, else the TCP peer host (unsecured mode). See ADR-0014.
internal fun ApplicationCall.callerKey(): String = principal<UserIdPrincipal>()?.name ?: request.local.remoteHost

/**
 * Installs the global + per-route RateLimit plugin; install order relative to the other plugins is preserved by the caller.
 * [callbackTokenResolver] resolves a presented callback token to its live run's id, or null; the `{ null }` default is
 * test-only — a caller omitting it keys every live run's callback token to the shared bucket, giving up run isolation.
 */
internal fun Application.configureRateLimiting(
    config: AppConfig,
    callbackTokenResolver: (String) -> Int? = { null },
) {
    val schemes = flattenAuthSchemes(config.server.apiAuth)
    val runnerDomains =
        config.runners.mapNotNull { (alias, cfg) -> (cfg as? RunnerConfig.External)?.let { RunnerDomainToken(alias, it.token) } }
    val runnerLimits =
        config.runners.mapNotNull { (alias, cfg) -> (cfg as? RunnerConfig.External)?.let { alias to runnerDomainRateLimit(it) } }.toMap()
    // The configured operator identities, built once here like the domain tokens: the principal set is
    // config-bounded, so the limiter's key set stays bounded too (ADR-0047 rule 4). See ADR-0014.
    val principalTokens =
        schemes.filterIsInstance<AuthConfig.Bearer>().flatMap { scheme ->
            scheme.tokens.map { (name, token) -> PrincipalToken(name, token.token) }
        }
    val sessionLimit = schemes.filterIsInstance<AuthConfig.Password>().firstOrNull()?.let(::SessionLimitVerifier)
    // Must match the mount condition of the login route: with no route, the path
    // stays in the global bucket like any other 404.
    val loginMounted = schemes.any { it is AuthConfig.Password }
    install(RateLimit) {
        // Ktor caches one limiter per (provider, key), so every exemption is a bounded-set key
        // (see globalRateLimitKey), never raw request data. See ADR-0014, ADR-0047 rule 4.
        global {
            requestKey { call ->
                globalRateLimitKey(
                    call.request.httpMethod,
                    call.request.path(),
                    call.request.runnerBearerToken(),
                    runnerDomains,
                    loginMounted,
                    GlobalLimitCredentials(
                        bearerToken = call.request.runnerBearerToken(),
                        // `callbackWhoamiRoutes` accepts either header; the key function must agree with it.
                        callbackToken =
                            call.request.headers[HomerHeaders.CALLBACK_TOKEN]?.takeIf { it.isNotBlank() }
                                ?: call.request.runnerBearerToken(),
                        sessionCookie = sessionLimit?.let { call.request.cookies[it.cookieName] },
                        principals = principalTokens,
                        sessionLimit = sessionLimit,
                        callbackProcess = callbackTokenResolver,
                    ),
                )
            }
            rateLimiter { _, key -> globalRateLimiter(key, config, runnerLimits) }
        }
        registerLoginLimiter(config)
        registerOidcLoginLimiter()
        registerPerCallerLimiter(config)
    }
}

/** The global limiter's bucket for [key], one of the [globalRateLimitKey] keys. */
private fun globalRateLimiter(
    key: Any,
    config: AppConfig,
    runnerLimits: Map<String, Int>,
): RateLimiter =
    when (key) {
        PROBE_LIMIT_KEY -> {
            RateLimiter.Unlimited
        }

        // Aggregate login and unverified-runner ceilings, and the per-principal and per-run buckets a verified
        // credential earns: one bucket each, the size of the global one (ADR-0047 rule 4, ADR-0014).
        LOGIN_LIMIT_KEY, RUNNER_UNVERIFIED_LIMIT_KEY, is PrincipalLimitKey, is RunLimitKey -> {
            RateLimiter.default(
                limit = config.server.rateLimit.limit,
                refillPeriod = config.server.rateLimit.refillPeriod.seconds,
            )
        }

        is RunnerDomainLimitKey -> {
            RateLimiter.default(limit = runnerLimits.getValue(key.alias), refillPeriod = 60.seconds)
        }

        else -> {
            RateLimiter.default(
                limit = config.server.rateLimit.limit,
                refillPeriod = config.server.rateLimit.refillPeriod.seconds,
            )
        }
    }

// Stricter per-IP cap on POST /api/v1/auth/login against brute-force guessing (`server.loginRateLimit`),
// keyed on `local.remoteHost` (not a spoofable X-Forwarded-For). See ADR-0011.
private fun RateLimitConfig.registerLoginLimiter(config: AppConfig) {
    register(RateLimitName("login")) {
        rateLimiter(
            limit = config.server.loginRateLimit.limit,
            refillPeriod = config.server.loginRateLimit.refillPeriod.seconds,
        )
        requestKey { call -> call.request.local.remoteHost }
    }
}

// OIDC login and callback share one per-IP limiter: a constant 60 per 60 s, never a config key (ADR-0014, ADR-0120).
private fun RateLimitConfig.registerOidcLoginLimiter() {
    register(RateLimitName("oidc-login")) {
        rateLimiter(limit = 60, refillPeriod = 60.seconds)
        requestKey { call -> call.request.local.remoteHost }
    }
}

// Per-caller bucket on the secured /api/v1 routes, layered under the global ceiling; keyed on the
// UserIdPrincipal every auth scheme sets, else the TCP peer IP. See ADR-0014.
private fun RateLimitConfig.registerPerCallerLimiter(config: AppConfig) {
    register(RateLimitName("perCaller")) {
        rateLimiter(
            limit = config.server.perCallerRateLimit.limit,
            refillPeriod = config.server.perCallerRateLimit.refillPeriod.seconds,
        )
        requestKey { call -> call.callerKey() }
    }
}

// Runner tar posts are bounded by the presented token's domain `maxTransferBytes`; output chunks
// and `next` bodies by the protocol; everything else by `server.maxRequestBodyBytes`.
internal fun runnerRouteBodyLimit(
    config: AppConfig,
    path: String,
    token: String?,
): Long {
    val default = config.server.maxRequestBodyBytes
    if (!path.startsWith("/api/v1/runner/sessions/")) return default
    val domains = config.runners.values.filterIsInstance<RunnerConfig.External>()
    if (domains.isEmpty()) return default
    return when {
        // The CALLER's ceiling, not the widest configured one: this limit is spent before the
        // route authenticates, so resolve the domain from the presented token here.
        path.endsWith("/tar") -> matchRunnerDomain(domains, token) { it.token }?.maxTransferBytes ?: default

        path.endsWith("/output") -> RunnerProtocol.MAX_OUTPUT_CHUNK_BYTES.toLong()

        path.endsWith("/next") -> RunnerProtocol.MAX_NEXT_BODY_BYTES.toLong()

        else -> default
    }
}
