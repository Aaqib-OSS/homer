package homer.app.models

import com.charleskorn.kaml.YamlContentPolymorphicSerializer
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlScalar
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement

@Serializable(with = TokenConfigSerializer::class)
data class TokenConfig(
    val token: String,
    override val role: String? = null,
    override val grants: List<Grant> = emptyList(),
    override val endpoints: List<String>? = null,
) : Principaled {
    init {
        // A blank token would match the empty credential of `Authorization: Bearer `. resolveAuth
        // rebuilds via copy(), so this also rejects @SYSENV values that resolve to blank.
        require(token.isNotBlank()) { "TokenConfig.token must not be blank." }
        requireValidPrincipalRole(role, "TokenConfig")
    }

    override fun toString() = "TokenConfig(token=${redactSecret(token)}, role=$role, grants=$grants)"
}

@Serializable
internal data class TokenConfigObject(
    val token: String,
    val role: String? = null,
    val grants: List<Grant> = emptyList(),
    val endpoints: List<String>? = null,
)

private object ScalarTokenConfigSerializer : KSerializer<TokenConfig> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("TokenConfig.scalar", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder) = TokenConfig(decoder.decodeString())

    override fun serialize(
        encoder: Encoder,
        value: TokenConfig,
    ) = encoder.encodeString(value.token)
}

private object FullTokenConfigSerializer : KSerializer<TokenConfig> {
    private val delegate = TokenConfigObject.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun deserialize(decoder: Decoder): TokenConfig {
        val obj = delegate.deserialize(decoder)
        return TokenConfig(obj.token, obj.role, obj.grants, obj.endpoints)
    }

    override fun serialize(
        encoder: Encoder,
        value: TokenConfig,
    ) {
        delegate.serialize(encoder, TokenConfigObject(value.token, value.role, value.grants, value.endpoints))
    }
}

object TokenConfigSerializer : YamlContentPolymorphicSerializer<TokenConfig>(TokenConfig::class) {
    override fun selectDeserializer(node: YamlNode): DeserializationStrategy<TokenConfig> =
        when (node) {
            is YamlScalar -> ScalarTokenConfigSerializer
            else -> FullTokenConfigSerializer
        }

    override fun deserialize(decoder: Decoder): TokenConfig {
        if (decoder is JsonDecoder) {
            val element = decoder.decodeJsonElement()
            return when {
                element is JsonPrimitive -> {
                    TokenConfig(element.content)
                }

                element is JsonObject -> {
                    val obj = decoder.json.decodeFromJsonElement(TokenConfigObject.serializer(), element)
                    TokenConfig(obj.token, obj.role, obj.grants, obj.endpoints)
                }

                else -> {
                    throw SerializationException("Unexpected JSON element for TokenConfig: $element")
                }
            }
        }
        return super.deserialize(decoder)
    }

    // The base class would resolve to this serializer and recurse. The object form carries every field,
    // so a field added later cannot be dropped on encode.
    override fun serialize(
        encoder: Encoder,
        value: TokenConfig,
    ) = encoder.encodeSerializableValue(FullTokenConfigSerializer, value)
}

@Serializable
enum class Action {
    @SerialName("run")
    RUN,

    @SerialName("read")
    READ,

    @SerialName("control")
    CONTROL,

    @SerialName("edit")
    EDIT,

    @SerialName("debug")
    DEBUG,
}

/**
 * A grant over one or more agents (name glob patterns, `*` = all) and the
 * actions permitted on them. Agent-name matching reuses the same glob rules
 * the endpoint matcher used for paths. See ADR-0037.
 */
@Serializable
data class Grant(
    val agents: List<String>,
    val actions: List<Action>,
) {
    init {
        require(agents.isNotEmpty()) { "Grant.agents must not be empty." }
        require(actions.isNotEmpty()) { "Grant.actions must not be empty." }
    }

    fun matches(
        agentName: String,
        action: Action,
    ): Boolean = action in actions && agents.any { AgentNameMatcher.matches(it, agentName) }
}

internal object AgentNameMatcher {
    fun matches(
        pattern: String,
        name: String,
    ): Boolean =
        when {
            pattern == "*" -> true
            pattern.endsWith("*") -> name.startsWith(pattern.dropLast(1))
            else -> pattern == name
        }
}

/** Common authorization surface for the three principal kinds. */
interface Principaled {
    val role: String?
    val grants: List<Grant>

    /** Path allowlist replaced by `role` / `grants`; non-null is rejected at startup (ADR-0037). */
    val endpoints: List<String>?
}

/**
 * Parse-time check of a principal's `role`: `admin` if set. The rest of the authority rule is checked at
 * startup (validateNoLegacyEndpoints): no leftover `endpoints`, and at least one of `role: admin` or a
 * non-empty `grants` (both is allowed; `role` wins), so the error can name the migration fix.
 */
internal fun requireValidPrincipalRole(
    role: String?,
    who: String,
) {
    if (role != null) {
        require(role == "admin") { "$who.role must be 'admin' if set (got '$role')." }
    }
}

@Serializable
sealed class AuthConfig {
    @Serializable
    @SerialName("bearer")
    data class Bearer(
        val tokens: Map<String, TokenConfig>,
    ) : AuthConfig() {
        init {
            // A token's map key is its UserIdPrincipal name verbatim: `session:`, `hmac:`, `system:` and `oidc:`
            // are reserved principal namespaces; see ADR-0038, ADR-0016, ADR-0120.
            tokens.keys.forEach { key ->
                require(!key.startsWith("session:")) {
                    "AuthConfig.Bearer token key '$key' must not start with the reserved 'session:' prefix " +
                        "(claimed by cookie/session auth; see ADR-0016)."
                }
                require(!key.startsWith("hmac:")) {
                    "AuthConfig.Bearer token key '$key' must not start with the reserved 'hmac:' prefix " +
                        "(claimed by HMAC key principals; see ADR-0016)."
                }
                require(!key.startsWith("system:")) {
                    "AuthConfig.Bearer token key '$key' must not start with the reserved 'system:' prefix " +
                        "(claimed by internal synthetic owners such as 'system:cron'; see ADR-0016)."
                }
                require(!key.startsWith("oidc:")) {
                    "AuthConfig.Bearer token key '$key' must not start with the reserved 'oidc:' prefix " +
                        "(claimed by OIDC login principals; see ADR-0120)."
                }
            }
        }
    }

    @Serializable
    @SerialName("hmac")
    data class Hmac(
        val keys: Map<String, HmacKeyConfig>,
    ) : AuthConfig()

    /**
     * Username + password authentication via an HMAC-signed `HttpOnly` session cookie. `sessionSecret` and the
     * optional `sessionSecretPrevious` rotation key sign it and resolve through `SysEnvResolver`; `sessionTtlMin`
     * is the cookie's `Max-Age` and the payload's `exp`. Per-user `role`/`grants` as Bearer (ADR-0037). See ADR-0011.
     */
    @Serializable
    @SerialName("password")
    data class Password(
        val users: Map<String, PasswordUserConfig>,
        val sessionSecret: String,
        val sessionSecretPrevious: String? = null,
        val sessionTtlMin: Int = 720,
        val cookieName: String = "homer_session",
        val cookieSecure: Boolean = true,
        val cookieSameSite: SameSiteMode = SameSiteMode.LAX,
        val bcryptCost: Int = 12,
    ) : AuthConfig() {
        init {
            require(users.isNotEmpty()) { "AuthConfig.Password.users must not be empty." }
            require(sessionSecret.isNotBlank()) { "AuthConfig.Password.sessionSecret must not be blank." }
            require(sessionTtlMin > 0) { "AuthConfig.Password.sessionTtlMin must be > 0." }
            require(bcryptCost in 4..15) { "AuthConfig.Password.bcryptCost must be in 4..15." }
            require(cookieName.isNotBlank()) { "AuthConfig.Password.cookieName must not be blank." }
            // SameSite=None cookies are dropped by browsers unless Secure is set.
            require(cookieSameSite != SameSiteMode.NONE || cookieSecure) {
                "AuthConfig.Password.cookieSameSite=NONE requires cookieSecure=true (browsers reject " +
                    "SameSite=None without Secure). See ADR-0028."
            }
        }

        override fun toString() =
            "Password(users=$users, sessionSecret=${redactSecret(sessionSecret)}, " +
                "sessionSecretPrevious=${redactSecret(sessionSecretPrevious)}, sessionTtlMin=$sessionTtlMin, " +
                "cookieName=$cookieName, cookieSecure=$cookieSecure, cookieSameSite=$cookieSameSite, bcryptCost=$bcryptCost)"
    }

    /**
     * OIDC browser login against one configured issuer. Every field mirrors [OidcSettings]; the validation
     * rules live there so the config model and the auth layer share one rule set (ADR-0120).
     */
    @Serializable
    @SerialName("oidc")
    data class Oidc(
        val issuer: String,
        val clientId: String,
        val clientSecret: String,
        val redirectUri: String,
        val sessionSecret: String,
        val sessionSecretPrevious: String? = null,
        val access: OidcAccessRule,
        val mappings: List<OidcMapping>,
        val principalClaim: String = "sub",
        val claimsFrom: OidcClaimsSource = OidcClaimsSource.ID_TOKEN,
        val displayName: String = "Sign in with SSO",
        val scopes: List<String> = listOf("openid", "profile", "email"),
        val authParams: Map<String, String> = emptyMap(),
        val cookieName: String = "homer_oidc_session",
        val cookieSecure: Boolean = true,
        val cookieSameSite: SameSiteMode = SameSiteMode.LAX,
        val sessionMaxAgeMin: Int = 720,
        val refreshIntervalSec: Int = 600,
        val refreshGraceSec: Int = 600,
    ) : AuthConfig() {
        init {
            toSettings()
        }

        internal fun toSettings(): OidcSettings =
            OidcSettings(
                issuer = issuer,
                clientId = clientId,
                clientSecret = clientSecret,
                redirectUri = redirectUri,
                access = access,
                mappings = mappings,
                sessionSecret = sessionSecret,
                sessionSecretPrevious = sessionSecretPrevious,
                displayName = displayName,
                scopes = scopes,
                authParams = authParams,
                principalClaim = principalClaim,
                claimsFrom = claimsFrom,
                cookieName = cookieName,
                cookieSecure = cookieSecure,
                cookieSameSite = cookieSameSite,
                refreshIntervalSec = refreshIntervalSec,
                refreshGraceSec = refreshGraceSec,
                sessionMaxAgeMin = sessionMaxAgeMin,
            )

        override fun toString(): String =
            "Oidc(issuer=$issuer, clientId=$clientId, clientSecret=${redactSecret(clientSecret)}, " +
                "redirectUri=$redirectUri, access=$access, mappings=$mappings, " +
                "sessionSecret=${redactSecret(sessionSecret)}, " +
                "sessionSecretPrevious=${redactSecret(sessionSecretPrevious)}, displayName=$displayName, " +
                "scopes=$scopes, authParams=$authParams, principalClaim=$principalClaim, claimsFrom=$claimsFrom, " +
                "cookieName=$cookieName, cookieSecure=$cookieSecure, cookieSameSite=$cookieSameSite, " +
                "refreshIntervalSec=$refreshIntervalSec, refreshGraceSec=$refreshGraceSec, " +
                "sessionMaxAgeMin=$sessionMaxAgeMin)"
    }

    @Serializable
    @SerialName("combined")
    data class Combined(
        val schemes: List<AuthConfig>,
    ) : AuthConfig() {
        init {
            require(schemes.isNotEmpty()) {
                "AuthConfig.Combined.schemes must not be empty."
            }
            require(schemes.none { it is Combined }) {
                "AuthConfig.Combined cannot nest another Combined; flatten the list."
            }
            require(schemes.none { it is Unsecured }) {
                "AuthConfig.Combined cannot include Unsecured."
            }
            require(
                schemes.count { it is Bearer } <= 1 &&
                    schemes.count { it is Hmac } <= 1 &&
                    schemes.count { it is Password } <= 1 &&
                    schemes.count { it is Oidc } <= 1,
            ) {
                "AuthConfig.Combined.schemes may contain at most one Bearer, one Hmac, one Password, and one Oidc entry."
            }
        }
    }

    @Serializable
    @SerialName("unsecured")
    object Unsecured : AuthConfig()
}

/**
 * Unwrap [AuthConfig.Combined] / [AuthConfig.Unsecured] into the concrete schemes in
 * force. `null` (config omitted `apiAuth`) has no schemes — [homer.app.validateExplicitApiAuth]
 * rejects it at startup before any scheme is consulted.
 */
internal fun flattenAuthSchemes(auth: AuthConfig?): List<AuthConfig> =
    when (auth) {
        null -> emptyList()
        is AuthConfig.Combined -> auth.schemes
        is AuthConfig.Unsecured -> emptyList()
        is AuthConfig.Bearer, is AuthConfig.Hmac, is AuthConfig.Password, is AuthConfig.Oidc -> listOf(auth)
    }

@Serializable
data class PasswordUserConfig(
    val passwordHash: String,
    override val role: String? = null,
    override val grants: List<Grant> = emptyList(),
    override val endpoints: List<String>? = null,
) : Principaled {
    init {
        require(passwordHash.isNotBlank()) { "PasswordUserConfig.passwordHash must not be blank." }
        requireValidPrincipalRole(role, "PasswordUserConfig")
    }

    override fun toString() =
        "PasswordUserConfig(passwordHash=${redactSecret(passwordHash)}, role=$role, grants=$grants, endpoints=$endpoints)"
}

@Serializable
data class HmacKeyConfig(
    val secret: String,
    override val role: String? = null,
    override val grants: List<Grant> = emptyList(),
    override val endpoints: List<String>? = null,
    val signatureHeader: String = "X-Homer-Signature",
    val algorithm: HmacAlgorithm = HmacAlgorithm.SHA256,
    val encoding: HmacEncoding = HmacEncoding.HEX,
    val prefix: String = "",
    val payloadTemplate: String = "{{body}}",
    val timestampHeader: String? = null,
    val replayToleranceSec: Long = 300,
) : Principaled {
    init {
        // A blank secret is a public HMAC key. resolveAuth rebuilds via copy(), so this also rejects
        // @SYSENV values that resolve to blank.
        require(secret.isNotBlank()) { "HmacKeyConfig.secret must not be blank" }
        require(signatureHeader.isNotBlank()) {
            "HmacKeyConfig.signatureHeader must not be blank"
        }
        require(replayToleranceSec > 0) {
            "HmacKeyConfig.replayToleranceSec must be > 0; got $replayToleranceSec"
        }
        val knownTokens = setOf("{{body}}", "{{timestamp}}", "{{method}}", "{{path}}", "{{query}}")
        val used =
            Regex("\\{\\{[^}]+}}")
                .findAll(payloadTemplate)
                .map { it.value }
                .toSet()
        val unknown = used - knownTokens
        require(unknown.isEmpty()) {
            "HmacKeyConfig.payloadTemplate contains unknown tokens: $unknown. Allowed: $knownTokens"
        }
        require(timestampHeader != null || "{{timestamp}}" !in used) {
            "HmacKeyConfig.payloadTemplate uses {{timestamp}} but timestampHeader is null"
        }
        // The mirror rule: a freshness-checked timestamp must also be MAC-bound, or a captured
        // signature replays forever with a fresh unsigned header.
        require(timestampHeader == null || "{{timestamp}}" in used) {
            "HmacKeyConfig.timestampHeader is set but payloadTemplate does not include {{timestamp}}; " +
                "an unsigned timestamp provides no replay protection (e.g. use \"{{timestamp}}.{{body}}\")"
        }
        requireValidPrincipalRole(role, "HmacKeyConfig")
    }

    override fun toString() =
        "HmacKeyConfig(secret=${redactSecret(secret)}, role=$role, grants=$grants, endpoints=$endpoints, " +
            "signatureHeader=$signatureHeader, algorithm=$algorithm, encoding=$encoding, prefix=$prefix, " +
            "payloadTemplate=$payloadTemplate, timestampHeader=$timestampHeader, replayToleranceSec=$replayToleranceSec)"
}

@Serializable
enum class HmacAlgorithm {
    @SerialName("sha1")
    SHA1,

    @SerialName("sha256")
    SHA256,

    @SerialName("sha512")
    SHA512,
    ;

    val javaName: String get() = "Hmac$name" // HmacSHA1 / HmacSHA256 / HmacSHA512
}

/**
 * `SameSite` attribute of a session cookie issued by a cookie scheme ([AuthConfig.Password] or [AuthConfig.Oidc]); `LAX` is the default.
 * `NONE` is for a console on a different origin than the API and requires `cookieSecure = true`. CSRF defense is the `X-Homer-CSRF` header
 * guard plus pinned credentialed CORS (ADR-0016), not SameSite. See ADR-0028.
 */
@Serializable
enum class SameSiteMode {
    @SerialName("lax")
    LAX,

    @SerialName("none")
    NONE,

    @SerialName("strict")
    STRICT,
    ;

    /** The literal value written to the cookie's `SameSite` attribute. */
    val cookieValue: String
        get() =
            when (this) {
                LAX -> "Lax"
                NONE -> "None"
                STRICT -> "Strict"
            }
}

@Serializable
enum class HmacEncoding {
    @SerialName("hex")
    HEX,

    @SerialName("base64")
    BASE64,
}
