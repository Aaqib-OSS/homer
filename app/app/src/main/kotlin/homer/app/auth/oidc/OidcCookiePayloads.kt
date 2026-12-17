package homer.app.auth.oidc

import homer.app.models.redactSecret
import kotlinx.serialization.Serializable

/** Login-transaction state carried in the encrypted state cookie. See ADR-0120. */
@Serializable
internal data class OidcStatePayload(
    val state: String,
    val nonce: String,
    val codeVerifier: String,
    val returnTo: String,
    val exp: Long,
    val ver: Int = 1,
) {
    override fun toString(): String =
        "OidcStatePayload(state=${redactSecret(state)}, nonce=${redactSecret(nonce)}, " +
            "codeVerifier=${redactSecret(codeVerifier)}, returnTo=$returnTo, exp=$exp, ver=$ver)"
}

/** The encrypted session cookie's identity, claims and refresh token. See ADR-0120. */
@Serializable
internal data class OidcSessionPayload(
    val principal: String,
    val sub: String,
    val claimValues: Map<String, Set<String>>,
    val refreshToken: String,
    val renewAt: Long,
    val graceUntil: Long? = null,
    val sessionExp: Long,
    val ver: Int = 1,
) {
    override fun toString(): String =
        "OidcSessionPayload(principal=$principal, sub=$sub, claimValues=$claimValues, " +
            "refreshToken=${redactSecret(refreshToken)}, renewAt=$renewAt, graceUntil=$graceUntil, " +
            "sessionExp=$sessionExp, ver=$ver)"
}
