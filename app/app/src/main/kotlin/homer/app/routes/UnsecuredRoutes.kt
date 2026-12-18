package homer.app.routes

import homer.app.auth.HomerSession
import homer.app.auth.bearerCredential
import homer.app.auth.oidc.OidcFailure
import homer.app.auth.oidc.OidcRouteWiring
import homer.app.auth.oidc.OidcSessionResolution
import homer.app.auth.oidc.clearSessionCookie
import homer.app.auth.oidc.endOidcSession
import homer.app.auth.oidc.handleOidcCallback
import homer.app.auth.oidc.handleOidcLogin
import homer.app.auth.oidc.normalizedReturnOrigins
import homer.app.auth.oidc.resolveOidcSession
import homer.app.auth.oidc.writeSessionCookie
import homer.app.auth.principalFor
import homer.app.infra.PasswordVerifier
import homer.app.models.AuthConfig
import homer.app.models.AuthMethodsOidc
import homer.app.models.AuthMethodsResponse
import homer.app.models.ErrorResponse
import homer.app.models.LivenessResponse
import homer.app.models.LoginRequest
import homer.app.models.LoginResponse
import homer.app.models.MeResponse
import homer.app.models.ReadinessResponse
import homer.app.services.Authorizer
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.sessions.clear
import io.ktor.server.sessions.get
import io.ktor.server.sessions.sessions
import io.ktor.server.sessions.set

/**
 * The unsecured /api/v1 routes: liveness/readiness probes and the /api/v1/auth login/logout/me endpoints, mounted
 * outside the authenticate wrapper so probes and the cookie handshake work without a token.
 */
internal fun Route.apiV1UnsecuredRoutes(deps: ApiDeps) {
    // Outside the auth wrapper: kubelet and reverse-proxy probes send no Authorization header.
    probeRoutes(deps.unsecuredDeps())

    // Auth routes sit outside the wrapper: /login is unauthenticated, /logout works with a stale cookie, and
    // /me reads its one credential itself, never FirstSuccessful, which would mix principals. See ADR-0011.
    val passwordScheme = deps.passwordScheme
    if (passwordScheme != null) {
        sessionAuthRoutes(deps.unsecuredDeps(), passwordScheme)
    }
    val bearerScheme = deps.bearerScheme
    val oidc = deps.oidc
    authMethodsRoute(
        AuthMethodsResponse(
            password = passwordScheme != null,
            oidc = oidc?.let { AuthMethodsOidc(label = it.settings.displayName) },
        ),
    )
    if (oidc != null) {
        oidcAuthRoutes(deps.unsecuredDeps(), oidc)
    }
    logoutRoute(passwordScheme, oidc)
    if (passwordScheme != null || bearerScheme != null || oidc != null) {
        meRoute(deps.authorizer, passwordScheme, bearerScheme, oidc)
    }
}

/** `GET /api/v1/auth/methods`: the public login-page discovery of enabled interactive methods. */
private fun Route.authMethodsRoute(methods: AuthMethodsResponse) {
    get("/api/v1/auth/methods") {
        call.respond(methods)
    }
}

/** `GET /api/v1/auth/oidc/login` and `/callback`: the browser OIDC handshake, limiter-guarded per caller. */
private fun Route.oidcAuthRoutes(
    deps: UnsecuredDeps,
    oidc: OidcRouteWiring,
) {
    // Normalized once at wiring, never per request: returnTo matching compares against this one form.
    val allowedOrigins = normalizedReturnOrigins(deps.corsAllowedOrigins)
    route("/api/v1/auth/oidc") {
        rateLimit(RateLimitName("oidc-login")) {
            get("/login") {
                handleOidcLogin(call, oidc, allowedOrigins)
            }
            get("/callback") {
                handleOidcCallback(call, oidc, allowedOrigins)
            }
        }
    }
}

/** `GET /api/v1/livez` and `GET /api/v1/readyz`: the liveness and readiness probes. */
private fun Route.probeRoutes(deps: UnsecuredDeps) {
    with(deps) {
        route("/api/v1") {
            // Liveness, always 200: wire `livenessProbe` here, never to /readyz, whose 503 during
            // drain would restart the pod mid-drain.
            get("/livez") {
                call.respond(LivenessResponse())
            }
            // Readiness, 503 once ApplicationStopping fires: wire `readinessProbe` and upstream health checks
            // here so the LB drops the pod when drain starts.
            get("/readyz") {
                if (isDraining.get()) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ReadinessResponse(status = "draining"))
                } else {
                    call.respond(ReadinessResponse(status = "ready"))
                }
            }
        }
    }
}

/** `POST /api/v1/auth/login`: the password session-cookie handshake. */
private fun Route.sessionAuthRoutes(
    deps: UnsecuredDeps,
    passwordScheme: AuthConfig.Password,
) {
    with(deps) {
        route("/api/v1/auth") {
            rateLimit(RateLimitName("login")) {
                post("/login") {
                    val req = call.receiveOr400<LoginRequest>("Invalid login body: expected { username, password }")
                    if (!credentialsMatch(passwordVerifier, passwordScheme, req)) {
                        call.respond(HttpStatusCode.Unauthorized, ErrorResponse(msg = "Invalid credentials"))
                        return@post
                    }
                    val now =
                        java.time.Instant
                            .now()
                            .epochSecond
                    call.sessions.set(
                        HomerSession(
                            username = req.username,
                            exp = now + passwordScheme.sessionTtlMin.toLong() * 60L,
                        ),
                    )
                    call.respond(LoginResponse(username = req.username))
                }
            }
        }
    }
}

/**
 * `POST /api/v1/auth/logout`, mounted when a cookie session can exist: always `204`. Ends the OIDC session
 * ([endOidcSession]) and clears the password session; `Sessions` is installed only with a password scheme.
 */
private fun Route.logoutRoute(
    passwordScheme: AuthConfig.Password?,
    oidc: OidcRouteWiring?,
) {
    if (passwordScheme == null && oidc == null) return
    post("/api/v1/auth/logout") {
        oidc?.let { endOidcSession(call, it) }
        if (passwordScheme != null) call.sessions.clear<HomerSession>()
        call.respond(HttpStatusCode.NoContent)
    }
}

/**
 * `GET /api/v1/auth/me`: the bearer token's principal when present, else a valid or renewing OIDC session
 * cookie's, else the password session's. A dead OIDC cookie falls through; a refused renewal answers 401.
 */
private fun Route.meRoute(
    authorizer: Authorizer,
    passwordScheme: AuthConfig.Password?,
    bearerScheme: AuthConfig.Bearer?,
    oidc: OidcRouteWiring?,
) {
    get("/api/v1/auth/me") {
        val credential = bearerCredential(call.request.headers[HttpHeaders.Authorization])
        when {
            bearerScheme != null && credential != null -> call.respondBearerMe(authorizer, bearerScheme, credential)
            oidc != null -> call.respondOidcSessionMe(passwordScheme, oidc)
            passwordScheme != null -> call.respondSessionMe(passwordScheme)
            else -> call.respond(HttpStatusCode.Unauthorized)
        }
    }
}

private suspend fun ApplicationCall.respondOidcSessionMe(
    passwordScheme: AuthConfig.Password?,
    oidc: OidcRouteWiring,
) {
    when (val resolution = resolveOidcSession(oidc, request.cookies[oidc.settings.cookieName])) {
        is OidcSessionResolution.Admitted -> {
            resolution.newCookie?.let { writeSessionCookie(this, oidc.settings, it) }
            respondOidcMe(oidc, resolution.principal)
        }

        is OidcSessionResolution.Refused -> {
            respondOidcRefused(passwordScheme, oidc, resolution.clearCookie)
        }

        OidcSessionResolution.Busy -> {
            throw OidcFailure.Busy()
        }
    }
}

private suspend fun ApplicationCall.respondOidcRefused(
    passwordScheme: AuthConfig.Password?,
    oidc: OidcRouteWiring,
    clearCookie: Boolean,
) {
    if (clearCookie) {
        clearSessionCookie(this, oidc.settings)
        respondOidcMe(oidc, null)
    } else if (passwordScheme != null) {
        respondSessionMe(passwordScheme)
    } else {
        respondOidcMe(oidc, null)
    }
}

/** The `/me` answer for the OIDC session cookie: its directory grants, or `401` when absent, expired or unmatched. */
private suspend fun ApplicationCall.respondOidcMe(
    oidc: OidcRouteWiring,
    principal: String?,
) {
    val held = principal?.let { oidc.directory.grantsFor(it) }
    if (principal == null || held == null) {
        respond(HttpStatusCode.Unauthorized, ErrorResponse(msg = "Not authenticated"))
        return
    }
    respondMe(principal, held)
}

/** The `/me` answer for [credential]: `401` with no body, as every secured route does, unless a token of [scheme]. */
private suspend fun ApplicationCall.respondBearerMe(
    authorizer: Authorizer,
    scheme: AuthConfig.Bearer,
    credential: String,
) {
    val principal = scheme.principalFor(credential)
    val held = principal?.let(authorizer::principalGrants)
    if (principal == null || held == null) {
        respond(HttpStatusCode.Unauthorized)
        return
    }
    respondMe(principal, held)
}

private suspend fun ApplicationCall.respondMe(
    principal: String,
    held: Authorizer.PrincipalGrants,
) {
    respond(MeResponse(username = principal, role = if (held.admin) "admin" else null, grants = held.grants))
}

/** The `/me` answer for the session cookie: its user's role and grants, or `401` when absent, expired or revoked. */
private suspend fun ApplicationCall.respondSessionMe(passwordScheme: AuthConfig.Password) {
    val session = sessions.get<HomerSession>()
    if (session == null ||
        session.exp <=
        java.time.Instant
            .now()
            .epochSecond
    ) {
        respond(HttpStatusCode.Unauthorized, ErrorResponse(msg = "Not authenticated"))
        return
    }
    val user = passwordScheme.users[session.username]
    if (user == null) {
        respond(HttpStatusCode.Unauthorized, ErrorResponse(msg = "User no longer exists"))
        return
    }
    respond(MeResponse(username = session.username, role = user.role, grants = user.grants))
}

/**
 * Whether [req] names a user of [passwordScheme] and that user's password. A missing user still runs a bcrypt verify
 * against a dummy hash bound to the configured `bcryptCost`, so a 401 takes the same time (ADR-0011).
 */
private fun credentialsMatch(
    passwordVerifier: PasswordVerifier,
    passwordScheme: AuthConfig.Password,
    req: LoginRequest,
): Boolean {
    val user = passwordScheme.users[req.username]
    return if (user == null) {
        passwordVerifier.verify(
            req.password,
            passwordVerifier.dummyHashAtCost(passwordScheme.bcryptCost),
        )
        false
    } else {
        passwordVerifier.verify(req.password, user.passwordHash)
    }
}
