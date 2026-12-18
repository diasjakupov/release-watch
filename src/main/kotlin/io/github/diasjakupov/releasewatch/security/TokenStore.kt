package io.github.diasjakupov.releasewatch.security

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * The bearer token that guards the HTTP transport.
 * Made once with 32 random bytes and kept in a file only its owner can read.
 * RELEASE_WATCH_TOKEN overrides the file, for platforms that inject secrets as env vars.
 */
object TokenStore {
    data class Loaded(val token: String, val createdNow: Boolean, val fromEnv: Boolean)

    fun load(file: Path, env: Map<String, String> = System.getenv()): Loaded {
        env["RELEASE_WATCH_TOKEN"]?.trim()?.takeIf { it.isNotEmpty() }?.let {
            require(it.length >= 24) { "RELEASE_WATCH_TOKEN is too short; use at least 24 characters" }
            return Loaded(it, createdNow = false, fromEnv = true)
        }
        if (Files.exists(file)) {
            val token = Files.readString(file).trim()
            require(token.length >= 24) { "Token file $file is empty or too short; delete it to make a new one" }
            return Loaded(token, createdNow = false, fromEnv = false)
        }
        val token = generate()
        file.toAbsolutePath().parent?.let { Files.createDirectories(it) }
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        } catch (_: UnsupportedOperationException) {
            Files.createFile(file)
        }
        Files.writeString(file, token)
        return Loaded(token, createdNow = true, fromEnv = false)
    }

    fun generate(): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** Constant-time comparison so the token can't be guessed byte by byte from timing. */
    fun matches(expected: String, given: String?): Boolean =
        given != null && MessageDigest.isEqual(expected.toByteArray(), given.toByteArray())
}
