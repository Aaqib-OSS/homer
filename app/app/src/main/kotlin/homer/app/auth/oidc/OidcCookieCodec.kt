package homer.app.auth.oidc

import homer.app.MIN_SESSION_SECRET_LEN
import homer.app.models.redactSecret
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal enum class OidcCookiePurpose(
    val info: String,
) {
    STATE("homer-oidc-state-v1"),
    SESSION("homer-oidc-session-v1"),
}

internal const val MAX_COOKIE_BYTES = 4096

internal class OidcCookieTooLargeException(
    val size: Int,
) : IllegalStateException("OIDC cookie exceeds $MAX_COOKIE_BYTES bytes.")

private const val VERSION: Byte = 0x01
private const val NONCE_BYTES = 12
private const val TAG_BITS = 128
private const val KEY_BYTES = 32
private const val MIN_TOKEN_BYTES = 1 + NONCE_BYTES + TAG_BITS / 8
private const val AES_GCM = "AES/GCM/NoPadding"
private const val HMAC_SHA256 = "HmacSHA256"

/**
 * Sealed OIDC state/session cookies: per-purpose HKDF-SHA256 keys, AES-256-GCM, current-then-previous
 * secret rotation. See ADR-0120. Consumers stay in the HTTP layer (ADR-0083): a service or executor
 * consumer of the flow needs an ADR-0083 port, or the codec moves below the layer line first.
 */
internal class OidcCookieCodec(
    private val currentSecret: String,
    private val previousSecret: String?,
) {
    private val random = SecureRandom()
    private val json = Json { ignoreUnknownKeys = true }
    private val currentKeys: PurposeKeys
    private val previousKeys: PurposeKeys?

    init {
        requireSecret(currentSecret, "current")
        previousSecret?.takeUnless { it.isBlank() }?.let { requireSecret(it, "previous") }
        currentKeys = PurposeKeys(currentSecret)
        previousKeys = previousSecret?.takeUnless { it.isBlank() }?.let(::PurposeKeys)
    }

    /** base64url(0x01 || nonce || ciphertext+tag), fresh nonce per call; refuses a token over the bound. */
    fun <T> seal(
        value: T,
        serializer: KSerializer<T>,
        purpose: OidcCookiePurpose,
    ): String {
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val plaintext = json.encodeToString(serializer, value).toByteArray(Charsets.UTF_8)
        val token =
            Base64.getUrlEncoder().withoutPadding().encodeToString(
                byteArrayOf(VERSION) + nonce + encrypt(currentKeys[purpose], nonce, plaintext),
            )
        if (token.length > MAX_COOKIE_BYTES) throw OidcCookieTooLargeException(token.length)
        return token
    }

    /** The payload, or null on any failure; never throws and never checks `exp`/`sessionExp`. */
    fun <T> open(
        token: String,
        serializer: KSerializer<T>,
        purpose: OidcCookiePurpose,
    ): T? {
        if (token.length > MAX_COOKIE_BYTES) return null
        val raw = decode(token) ?: return null
        if (raw.size < MIN_TOKEN_BYTES || raw[0] != VERSION) return null
        val nonce = raw.copyOfRange(1, 1 + NONCE_BYTES)
        val ciphertext = raw.copyOfRange(1 + NONCE_BYTES, raw.size)
        return decrypt(currentKeys[purpose], nonce, ciphertext, serializer)
            ?: previousKeys?.let { decrypt(it[purpose], nonce, ciphertext, serializer) }
    }

    override fun toString(): String =
        "OidcCookieCodec(currentSecret=${redactSecret(currentSecret)}, previousSecret=${redactSecret(previousSecret)})"

    private fun decode(token: String): ByteArray? =
        try {
            Base64.getUrlDecoder().decode(token)
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun <T> decrypt(
        key: SecretKeySpec,
        nonce: ByteArray,
        ciphertext: ByteArray,
        serializer: KSerializer<T>,
    ): T? =
        try {
            val plaintext =
                Cipher.getInstance(AES_GCM).run {
                    init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
                    doFinal(ciphertext)
                }
            json.decodeFromString(serializer, plaintext.toString(Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }

    private fun encrypt(
        key: SecretKeySpec,
        nonce: ByteArray,
        plaintext: ByteArray,
    ): ByteArray =
        Cipher.getInstance(AES_GCM).run {
            init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
            doFinal(plaintext)
        }

    private class PurposeKeys(
        secret: String,
    ) {
        private val byPurpose = OidcCookiePurpose.entries.associateWith { deriveKey(secret, it) }

        operator fun get(purpose: OidcCookiePurpose): SecretKeySpec = byPurpose.getValue(purpose)
    }

    private companion object {
        fun requireSecret(
            secret: String,
            which: String,
        ) {
            require(secret.isNotBlank() && secret.length >= MIN_SESSION_SECRET_LEN) {
                "OIDC cookie $which secret must be at least $MIN_SESSION_SECRET_LEN characters."
            }
        }

        /** RFC 5869: empty salt = HashLen zeroes, one 32-byte block (L = HashLen). */
        fun deriveKey(
            secret: String,
            purpose: OidcCookiePurpose,
        ): SecretKeySpec {
            val prk = hmac(ByteArray(KEY_BYTES), secret.toByteArray(Charsets.UTF_8))
            val info = purpose.info.toByteArray(Charsets.UTF_8)
            return SecretKeySpec(hmac(prk, info + byteArrayOf(1)), "AES")
        }

        fun hmac(
            key: ByteArray,
            data: ByteArray,
        ): ByteArray =
            Mac.getInstance(HMAC_SHA256).run {
                init(SecretKeySpec(key, HMAC_SHA256))
                doFinal(data)
            }
    }
}
