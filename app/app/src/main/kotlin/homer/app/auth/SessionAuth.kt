package homer.app.auth

import homer.app.models.AuthConfig
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.AuthenticationConfig
import io.ktor.server.auth.AuthenticationFailedCause
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.response.respond
import io.ktor.server.sessions.SessionTransportTransformer
import io.ktor.server.sessions.SessionTransportTransformerMessageAuthentication
import io.ktor.server.sessions.Sessions
import io.ktor.server.sessions.cookie
import io.ktor.server.sessions.get
import io.ktor.server.sessions.serialization.KotlinxSessionSerializer
import io.ktor.server.sessions.sessions
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.time.Instant

/**
 * Payload of the HttpOnly session cookie from `POST /api/v1/auth/login`. HMAC-signed, not encrypted, so the
 * holder can read it: never put a secret in. `ver` lets the provider reject old payloads after a format change.
 * See ADR-0011.
 */
@Serializable
data class HomerSession(
    val username: String,
    val exp: Long,
    val ver: Int = 1,
)

/**
 * Prefix on the [UserIdPrincipal] name of a cookie/session login, so guards (CSRF, rate-limit keying) tell it
 * from bearer/HMAC. Reserved: Bearer/HMAC config keys may not start with it. See ADR-0016.
 */
const val SESSION_PRINCIPAL_PREFIX = "session:"

/**
 * Prefix on the [UserIdPrincipal] name of an OIDC cookie login, so guards (CSRF) tell it from bearer/HMAC.
 * Reserved: OIDC principals never resolve through `Authorizer.principals`. See ADR-0016, ADR-0120.
 */
const val OIDC_PRINCIPAL_PREFIX = "oidc:"

/**
 * `SessionTransportTransformer` that signs with `currentKey` and accepts `currentKey` or `previousKey` (Ktor's MAC
 * transformer is single-key). Rotation: set `sessionSecretPrevious` to the old and `sessionSecret` to the new,
 * deploy, wait `sessionTtlMin`, drop the previous. See ADR-0011.
 */
internal class MultiKeyMacTransformer(
    private val current: SessionTransportTransformerMessageAuthentication,
    private val previous: SessionTransportTransformerMessageAuthentication?,
) : SessionTransportTransformer {
    override fun transformRead(transportValue: String): String? =
        current.transformRead(transportValue) ?: previous?.transformRead(transportValue)

    override fun transformWrite(transportValue: String): String = current.transformWrite(transportValue)
}

/** The MAC transformer accepting [AuthConfig.Password.sessionSecret] or `sessionSecretPrevious`. See ADR-0011. */
internal fun multiKeyMacTransformer(scheme: AuthConfig.Password): MultiKeyMacTransformer =
    MultiKeyMacTransformer(
        current =
            SessionTransportTransformerMessageAuthentication(
                scheme.sessionSecret.toByteArray(Charsets.UTF_8),
                "HmacSHA256",
            ),
        previous =
            scheme.sessionSecretPrevious?.let { prev ->
                SessionTransportTransformerMessageAuthentication(
                    prev.toByteArray(Charsets.UTF_8),
                    "HmacSHA256",
                )
            },
    )

// One session verdict for the auth provider and the limiter's pre-auth check, so the contract (unexpired,
// username still configured) cannot drift between the two paths (ADR-0014).
internal fun sessionUser(
    session: HomerSession?,
    scheme: AuthConfig.Password,
): String? =
    session
        ?.takeIf { it.exp > Instant.now().epochSecond && scheme.users.containsKey(it.username) }
        ?.username

/**
 * Verifies a password scheme's session cookie without the auth pipeline, so the global limiter can key a
 * signed-in operator to its own bucket before authentication runs; every other outcome is null, which keys the
 * request to the shared bucket, never a name the cookie carries (ADR-0014).
 */
internal class SessionLimitVerifier(
    private val scheme: AuthConfig.Password,
) {
    private val transformer = multiKeyMacTransformer(scheme)

    /** The cookie the scheme's session is carried in. */
    val cookieName: String get() = scheme.cookieName

    /** The configured username [cookieValue] verifies to, or null. */
    fun sessionLimitUser(cookieValue: String?): String? {
        if (cookieValue.isNullOrEmpty()) return null
        val payload = transformer.transformRead(cookieValue) ?: return null
        return sessionUser(decodeSession(payload), scheme)
    }

    private fun decodeSession(payload: String): HomerSession? =
        try {
            Json.decodeFromString(HomerSession.serializer(), payload)
        } catch (_: SerializationException) {
            null
        }
}

/**
 * Install the `Sessions` plugin for password auth. Must be called BEFORE
 * `install(Authentication)` — Ktor enforces that order at plugin-install time.
 */
fun Application.installPasswordSessions(scheme: AuthConfig.Password) {
    install(Sessions) {
        cookie<HomerSession>(scheme.cookieName) {
            cookie.path = "/"
            cookie.httpOnly = true
            cookie.secure = scheme.cookieSecure
            cookie.maxAgeInSeconds = scheme.sessionTtlMin.toLong() * 60L
            cookie.extensions["SameSite"] = scheme.cookieSameSite.cookieValue
            serializer = KotlinxSessionSerializer(HomerSession.serializer(), Json)
            transform(multiKeyMacTransformer(scheme))
        }
    }
}

/**
 * Registers the `auth-session` provider in the `install(Authentication)` block; authenticates only, grants are
 * enforced at the route (ADR-0037). A missing or unsigned session, an expired `exp`, or a user absent from `users`
 * (revoked since login) gives 401. The caller adds `providerName` to `authNames`.
 */
fun AuthenticationConfig.passwordSessionProvider(
    providerName: String,
    scheme: AuthConfig.Password,
) {
    provider(providerName) {
        authenticate { context ->
            val call = context.call
            val session = call.sessions.get<HomerSession>()
            val user = sessionUser(session, scheme)
            if (session == null) {
                context.challenge("SessionAuth", AuthenticationFailedCause.NoCredentials) { challenge, c ->
                    c.respond(HttpStatusCode.Unauthorized)
                    challenge.complete()
                }
                return@authenticate
            }
            if (user == null) {
                context.challenge("SessionAuth", AuthenticationFailedCause.InvalidCredentials) { challenge, c ->
                    c.respond(HttpStatusCode.Unauthorized)
                    challenge.complete()
                }
                return@authenticate
            }
            context.principal(UserIdPrincipal("$SESSION_PRINCIPAL_PREFIX$user"))
        }
    }
}
