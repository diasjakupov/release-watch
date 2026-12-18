package io.github.diasjakupov.releasewatch.appstore

import io.github.diasjakupov.releasewatch.google.AccessTokenProvider
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64

/**
 * Signs App Store Connect API tokens (ES256 JWT) from a team API key (.p8).
 * Tokens live 15 minutes (Apple allows up to 20) and are reused until 2 minutes before expiry.
 * Uses only the JDK: P1363 output is the raw r||s signature JWT expects.
 */
class AppStoreConnectJwt(
    private val keyId: String,
    private val issuerId: String,
    private val privateKey: PrivateKey,
    private val clock: Clock = Clock.systemUTC(),
    private val lifetime: Duration = Duration.ofMinutes(15),
) : AccessTokenProvider {

    private val lock = Mutex()
    private var cached: Pair<String, Instant>? = null

    override suspend fun token(): String = lock.withLock {
        val now = clock.instant()
        cached?.let { (token, expiry) -> if (now.isBefore(expiry.minusSeconds(120))) return@withLock token }
        val expiry = now.plus(lifetime)
        sign(now, expiry).also { cached = it to expiry }
    }

    internal fun sign(issuedAt: Instant, expiresAt: Instant): String {
        val header = """{"alg":"ES256","kid":"${escape(keyId)}","typ":"JWT"}"""
        val payload = """{"iss":"${escape(issuerId)}","iat":${issuedAt.epochSecond},"exp":${expiresAt.epochSecond},"aud":"appstoreconnect-v1"}"""
        val signingInput = b64(header.toByteArray()) + "." + b64(payload.toByteArray())
        val signature = Signature.getInstance("SHA256withECDSAinP1363Format").run {
            initSign(privateKey)
            update(signingInput.toByteArray())
            sign()
        }
        return signingInput + "." + b64(signature)
    }

    companion object {
        private val encoder = Base64.getUrlEncoder().withoutPadding()
        private fun b64(bytes: ByteArray) = encoder.encodeToString(bytes)
        private fun escape(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")

        /** Reads Apple's AuthKey_XXXX.p8 (PKCS#8 PEM, EC P-256). */
        fun readPrivateKey(path: Path): PrivateKey = parsePrivateKey(Files.readString(path))

        fun parsePrivateKey(pem: String): PrivateKey {
            val base64 = pem.lineSequence()
                .filterNot { it.startsWith("-----") }
                .joinToString("") { it.trim() }
            require(base64.isNotEmpty()) { "The .p8 file is empty or not PEM" }
            val der = Base64.getDecoder().decode(base64)
            return KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der))
        }
    }
}
