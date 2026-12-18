package homer.app.auth.oidc

import com.nimbusds.oauth2.sdk.AuthorizationCode
import com.nimbusds.oauth2.sdk.AuthorizationCodeGrant
import com.nimbusds.oauth2.sdk.AuthorizationGrant
import com.nimbusds.oauth2.sdk.RefreshTokenGrant
import com.nimbusds.oauth2.sdk.ResponseType
import com.nimbusds.oauth2.sdk.Scope
import com.nimbusds.oauth2.sdk.TokenErrorResponse
import com.nimbusds.oauth2.sdk.TokenRequest
import com.nimbusds.oauth2.sdk.TokenRevocationRequest
import com.nimbusds.oauth2.sdk.auth.ClientSecretBasic
import com.nimbusds.oauth2.sdk.auth.Secret
import com.nimbusds.oauth2.sdk.http.HTTPResponse
import com.nimbusds.oauth2.sdk.id.ClientID
import com.nimbusds.oauth2.sdk.id.State
import com.nimbusds.oauth2.sdk.pkce.CodeChallengeMethod
import com.nimbusds.oauth2.sdk.pkce.CodeVerifier
import com.nimbusds.oauth2.sdk.token.BearerAccessToken
import com.nimbusds.oauth2.sdk.token.RefreshToken
import com.nimbusds.openid.connect.sdk.AuthenticationRequest
import com.nimbusds.openid.connect.sdk.Nonce
import com.nimbusds.openid.connect.sdk.OIDCTokenResponse
import com.nimbusds.openid.connect.sdk.UserInfoRequest
import com.nimbusds.openid.connect.sdk.UserInfoResponse
import com.nimbusds.openid.connect.sdk.claims.UserInfo
import com.nimbusds.openid.connect.sdk.op.OIDCProviderMetadata
import com.nimbusds.openid.connect.sdk.token.OIDCTokens
import homer.app.infra.coRunCatching
import homer.app.models.OidcClaimsSource
import homer.app.models.OidcSettings
import homer.app.models.isLoopbackHttpIssuer
import homer.app.models.redactSecret
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Semaphore
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.net.URI

/** Client settings; cleartext HTTP is allowed only for a loopback issuer (CWE-319). */
internal fun OidcSettings.toClientSettings(): OidcClientSettings =
    OidcClientSettings(
        issuer = issuer,
        clientId = clientId,
        clientSecret = clientSecret,
        redirectUri = redirectUri,
        scopes = scopes,
        authParams = authParams,
        claimsFrom = claimsFrom,
        allowInsecureHttp = isLoopbackHttpIssuer(issuer),
    )

internal data class OidcClientSettings(
    val issuer: String,
    val clientId: String,
    val clientSecret: String,
    val redirectUri: String,
    val scopes: List<String>,
    val authParams: Map<String, String>,
    val claimsFrom: OidcClaimsSource,
    // Test-only escape hatch: an http issuer sends the client secret and tokens in cleartext (CWE-319).
    val allowInsecureHttp: Boolean = false,
) {
    override fun toString(): String =
        "OidcClientSettings(issuer=$issuer, clientId=$clientId, clientSecret=${redactSecret(clientSecret)}, " +
            "redirectUri=$redirectUri, scopes=$scopes, authParams=$authParams, claimsFrom=$claimsFrom)"
}

internal data class OidcTokenResult(
    val sub: String,
    val claims: Map<String, Any?>,
    val refreshToken: String?,
) {
    override fun toString(): String = "OidcTokenResult(sub=$sub, claims=$claims, refreshToken=${redactSecret(refreshToken)})"
}

internal sealed class OidcFailure(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    class Rejected(
        reason: String,
    ) : OidcFailure(reason)

    class Unavailable(
        reason: String,
        cause: Throwable? = null,
    ) : OidcFailure(reason, cause)

    class Busy : OidcFailure("IdP call limit reached")
}

internal const val MAX_CONCURRENT_IDP_CALLS = 16

internal const val MAX_CONCURRENT_REVOCATIONS = 4

internal val oidcClientLogger: Logger = LoggerFactory.getLogger(OidcProviderClient::class.java)

/**
 * OIDC provider client for the browser login flow: background discovery, authorization URI,
 * code exchange, refresh with userinfo fallback and best-effort revocation (ADR-0120).
 */
internal class OidcProviderClient(
    private val settings: OidcClientSettings,
    httpTimeoutMs: Int = DEFAULT_HTTP_TIMEOUT_MS,
    httpClientEngine: HttpClientEngine = CIO.create(),
) : AutoCloseable {
    internal var timing: OidcClientTiming = OidcClientTiming()

    private val sender = IdpHttpSender(httpTimeoutMs, httpClientEngine)
    private val discovery = OidcDiscovery(settings, sender, { timing }, oidcClientLogger)
    private val validationLock = Any()
    private val revocations = Semaphore(MAX_CONCURRENT_REVOCATIONS)

    @Volatile
    private var validation: OidcTokenValidation? = null

    fun start(scope: CoroutineScope) {
        discovery.start(scope)
    }

    val ready: Boolean get() = discovery.ready

    /** Whether the background discovery loop is still running; false once [close] stops it. */
    val discoveryRunning: Boolean
        get() = discovery.running

    override fun close() {
        discovery.stop()
        sender.close()
    }

    fun authorizationUri(
        state: String,
        nonce: String,
        codeVerifier: String,
    ): URI {
        require(isValidOpaque(state, MAX_STATE_LENGTH)) { "invalid state" }
        require(isValidOpaque(nonce, MAX_NONCE_LENGTH)) { "invalid nonce" }
        require(CODE_VERIFIER_PATTERN.matches(codeVerifier)) { "invalid code verifier" }
        val metadata = discovery.metadata() ?: throw OidcFailure.Unavailable("IdP not ready")
        val scope = Scope(*settings.scopes.toTypedArray())
        if (!scope.contains("openid")) scope.add("openid")
        val builder =
            AuthenticationRequest
                .Builder(ResponseType.CODE, scope, ClientID(settings.clientId), URI(settings.redirectUri))
                .endpointURI(metadata.getAuthorizationEndpointURI())
                .state(State(state))
                .nonce(Nonce(nonce))
                .codeChallenge(CodeVerifier(codeVerifier), CodeChallengeMethod.S256)
        settings.authParams.forEach { (name, value) ->
            if (!isReservedAuthParam(name)) builder.customParameter(name, value)
        }
        return builder.build().toURI()
    }

    suspend fun exchangeCode(
        code: String,
        codeVerifier: String,
        nonce: String,
    ): OidcTokenResult =
        coRunCatching { exchangeCodeInternal(code, codeVerifier, nonce) }
            .getOrElse { throw mapOidcFailure(it) }

    suspend fun refresh(
        refreshToken: String,
        expectedSub: String,
    ): OidcTokenResult =
        coRunCatching { refreshInternal(refreshToken, expectedSub) }
            .getOrElse { throw mapOidcFailure(it) }

    /**
     * Revokes [refreshToken] at the IdP, skipped while [MAX_CONCURRENT_REVOCATIONS] are in flight; a skip or failure
     * is logged at WARN with its reason, never the token, and not thrown (ADR-0120, ADR-0047 rule 5).
     */
    suspend fun revoke(refreshToken: String) {
        if (!revocations.tryAcquire()) {
            oidcClientLogger.warn("OIDC refresh-token revocation skipped: revocation limit reached")
            return
        }
        try {
            coRunCatching { revokeInternal(refreshToken) }
                .onFailure { oidcClientLogger.warn("OIDC refresh-token revocation failed: {}", mapOidcFailure(it).message) }
        } finally {
            revocations.release()
        }
    }

    private suspend fun exchangeCodeInternal(
        code: String,
        codeVerifier: String,
        nonce: String,
    ): OidcTokenResult {
        if (!isValidOpaque(code, MAX_CODE_LENGTH)) throw IdpRejectedException("invalid authorization code")
        if (!CODE_VERIFIER_PATTERN.matches(codeVerifier)) throw IdpRejectedException("invalid code verifier")
        if (!isValidOpaque(nonce, MAX_NONCE_LENGTH)) throw IdpRejectedException("invalid nonce")
        val metadata = requireMetadata()
        val validation = validationFor(metadata)
        val grant = AuthorizationCodeGrant(AuthorizationCode(code), URI(settings.redirectUri), CodeVerifier(codeVerifier))
        val tokens = executeTokenRequest(metadata, grant)
        val rawIdToken = tokens.getIDTokenString() ?: throw IdpRejectedException("missing ID token")
        val idToken = validation.validateIdToken(rawIdToken, nonce)
        val claims = claimsFor(validation, idToken, tokens.getAccessToken().value)
        return OidcTokenResult(idToken.sub, claims, tokens.getRefreshToken()?.value)
    }

    private suspend fun refreshInternal(
        refreshToken: String,
        expectedSub: String,
    ): OidcTokenResult {
        if (!isValidOpaque(refreshToken, MAX_REFRESH_TOKEN_LENGTH)) throw IdpRejectedException("invalid refresh token")
        if (!isValidExpectedSub(expectedSub)) throw IdpRejectedException("invalid expected subject")
        val metadata = requireMetadata()
        val validation = validationFor(metadata)
        val tokens = executeTokenRequest(metadata, RefreshTokenGrant(RefreshToken(refreshToken)))
        val nextRefreshToken = tokens.getRefreshToken()?.value ?: refreshToken
        val rawIdToken = tokens.getIDTokenString()
        return if (rawIdToken != null) {
            refreshedFromIdToken(validation, rawIdToken, tokens.getAccessToken().value, expectedSub, nextRefreshToken)
        } else {
            refreshedFromUserInfo(metadata, tokens.getAccessToken().value, expectedSub, nextRefreshToken)
        }
    }

    private suspend fun refreshedFromIdToken(
        validation: OidcTokenValidation,
        rawIdToken: String,
        accessToken: String,
        expectedSub: String,
        refreshToken: String,
    ): OidcTokenResult {
        val idToken = validation.validateIdToken(rawIdToken, null)
        if (idToken.sub != expectedSub) throw IdpRejectedException("subject mismatch")
        return OidcTokenResult(idToken.sub, claimsFor(validation, idToken, accessToken), refreshToken)
    }

    private suspend fun refreshedFromUserInfo(
        metadata: OIDCProviderMetadata,
        accessToken: String,
        expectedSub: String,
        refreshToken: String,
    ): OidcTokenResult {
        val endpoint = metadata.getUserInfoEndpointURI() ?: throw IdpRejectedException("userinfo endpoint missing")
        val response = sender.sendSuspend(UserInfoRequest(endpoint, BearerAccessToken(accessToken)).toHTTPRequest())
        if (response.statusCode in 500..599) throw IdpUnavailableException("IdP HTTP error")
        if (response.statusCode != HTTPResponse.SC_OK) throw IdpRejectedException("userinfo request rejected")
        val userInfo = parseUserInfo(response)
        val sub = userInfo.getSubject()?.value ?: throw IdpRejectedException("missing subject")
        if (sub != expectedSub) throw IdpRejectedException("subject mismatch")
        return OidcTokenResult(sub, LinkedHashMap(userInfo.toJSONObject()), refreshToken)
    }

    private fun parseUserInfo(response: HTTPResponse): UserInfo {
        val success =
            try {
                UserInfoResponse.parse(response).toSuccessResponse()
            } catch (_: Exception) {
                throw IdpRejectedException("invalid userinfo response")
            }
        return success.getUserInfo() ?: throw IdpRejectedException("invalid userinfo response")
    }

    private suspend fun executeTokenRequest(
        metadata: OIDCProviderMetadata,
        grant: AuthorizationGrant,
    ): OIDCTokens {
        val request = TokenRequest.Builder(metadata.getTokenEndpointURI(), clientAuth(), grant).build().toHTTPRequest()
        return parseTokenResponse(sender.sendSuspend(request))
    }

    private fun parseTokenResponse(response: HTTPResponse): OIDCTokens {
        when {
            response.statusCode in 500..599 -> throw IdpUnavailableException("IdP HTTP error")
            response.statusCode in 400..499 -> throw IdpRejectedException(tokenErrorReason(response))
            response.statusCode != HTTPResponse.SC_OK -> throw IdpRejectedException("token request rejected")
        }
        return try {
            OIDCTokenResponse.parse(response).getOIDCTokens()
        } catch (_: Exception) {
            throw IdpRejectedException("invalid token response")
        }
    }

    private fun tokenErrorReason(response: HTTPResponse): String {
        val code =
            try {
                TokenErrorResponse.parse(response).getErrorObject().getCode()
            } catch (_: Exception) {
                null
            }
        return if (code == "invalid_grant") "invalid_grant" else "token request rejected"
    }

    private suspend fun claimsFor(
        validation: OidcTokenValidation,
        idToken: ValidatedIdToken,
        accessToken: String,
    ): Map<String, Any?> =
        when (settings.claimsFrom) {
            OidcClaimsSource.ID_TOKEN -> idToken.claims
            OidcClaimsSource.ACCESS_TOKEN -> validation.validateAccessToken(accessToken)
        }

    private fun requireMetadata(): OIDCProviderMetadata = discovery.metadata() ?: throw IdpUnavailableException("IdP not ready")

    private fun validationFor(metadata: OIDCProviderMetadata): OidcTokenValidation {
        val current = validation
        if (current != null && current.metadata === metadata) return current
        synchronized(validationLock) {
            val latest = validation
            if (latest != null && latest.metadata === metadata) return latest
            val built =
                try {
                    OidcTokenValidation(metadata, settings, sender.resourceRetriever(), timing.jwksRateLimitMs)
                } catch (_: Exception) {
                    throw IdpUnavailableException("IdP metadata invalid")
                }
            validation = built
            return built
        }
    }

    private suspend fun revokeInternal(refreshToken: String) {
        if (!isValidOpaque(refreshToken, MAX_REFRESH_TOKEN_LENGTH)) return
        val endpoint = requireMetadata().getRevocationEndpointURI() ?: return
        val request = TokenRevocationRequest(endpoint, clientAuth(), RefreshToken(refreshToken)).toHTTPRequest()
        val status = sender.sendSuspend(request).statusCode
        if (status != HTTPResponse.SC_OK) throw IdpRejectedException("revocation answered HTTP $status")
    }

    private fun clientAuth(): ClientSecretBasic = ClientSecretBasic(ClientID(settings.clientId), Secret(settings.clientSecret))

    private fun mapOidcFailure(failure: Throwable): OidcFailure =
        when (failure) {
            is OidcFailure -> failure
            is IdpBusyException -> OidcFailure.Busy()
            is IdpTimeoutException -> OidcFailure.Unavailable(failure.reason)
            is IdpUnavailableException -> OidcFailure.Unavailable(failure.reason)
            is IdpRejectedException -> OidcFailure.Rejected(failure.reason)
            else -> OidcFailure.Unavailable("IdP call failed")
        }

    private fun isValidOpaque(
        value: String,
        maxLength: Int,
    ): Boolean = value.isNotEmpty() && value.length <= maxLength && value.all { it in '!'..'~' }

    private fun isValidExpectedSub(value: String): Boolean = value.isNotBlank() && value.length <= MAX_SUB_LENGTH

    private fun isReservedAuthParam(name: String): Boolean = name.lowercase() in RESERVED_AUTH_PARAMS

    private companion object {
        const val DEFAULT_HTTP_TIMEOUT_MS = 5_000
        const val MAX_STATE_LENGTH = 1024
        const val MAX_NONCE_LENGTH = 1024
        const val MAX_CODE_LENGTH = 2048
        const val MAX_REFRESH_TOKEN_LENGTH = 4096
        const val MAX_SUB_LENGTH = 1024
        val CODE_VERIFIER_PATTERN = Regex("^[A-Za-z0-9._~-]{43,128}$")
        val RESERVED_AUTH_PARAMS =
            setOf(
                "response_type",
                "client_id",
                "redirect_uri",
                "scope",
                "state",
                "nonce",
                "code_challenge",
                "code_challenge_method",
                "response_mode",
            )
    }
}
