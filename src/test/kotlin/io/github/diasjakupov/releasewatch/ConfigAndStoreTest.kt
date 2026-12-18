package io.github.diasjakupov.releasewatch

import io.github.diasjakupov.releasewatch.config.ConfigLoader
import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.domain.Verdict
import io.github.diasjakupov.releasewatch.security.TokenStore
import io.github.diasjakupov.releasewatch.store.Store
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConfigAndStoreTest {
    private val example = """
        server:
          allow_writes: false
        credentials:
          firebase_service_account: /keys/firebase.json
          play_service_account: /keys/play.json
          app_store_connect:
            key_id: ABC123
            issuer_id: 00000000-0000-0000-0000-000000000000
            private_key_file: /keys/AuthKey_ABC123.p8
        alerts:
          telegram:
            bot_token_file: /keys/telegram_token
            chat_id: "-1001234"
        apps:
          - id: plimm
            name: Plimm
            firebase_project: plimm-prod
            android:
              package_name: app.plimm
              firebase_app_id: "1:111:android:aaa"
            ios:
              app_store_id: "6400000000"
    """.trimIndent()

    @Test fun `example config parses with defaults`() {
        val c = ConfigLoader.parse(example)
        assertEquals("127.0.0.1", c.server.host)
        assertEquals(60, c.watch.intervalMinutes)
        assertEquals("production", c.apps.single().android!!.track)
        assertEquals("ABC123", c.credentials.appStoreConnect!!.keyId)
    }

    @Test fun `the example file in the repo parses`() {
        val file = java.nio.file.Path.of("config.example.yaml")
        if (Files.exists(file)) ConfigLoader.parse(file.readText())
    }

    @Test fun `bad config lists every problem`() {
        val e = assertFailsWith<IllegalArgumentException> {
            ConfigLoader.parse("""
                watch:
                  interval_minutes: 5
                apps:
                  - id: Plimm App
                  - id: other
                    android:
                      package_name: x.y
                      firebase_app_id: "1:2:android:3"
            """.trimIndent())
        }
        val msg = e.message!!
        assertTrue(msg.contains("interval"), msg)
        assertTrue(msg.contains("Plimm App"), msg)
        assertTrue(msg.contains("firebase_project"), msg)
    }

    @Test fun `unknown keys are rejected so typos don't pass silently`() {
        assertFailsWith<Exception> { ConfigLoader.parse(example.replace("allow_writes", "allow_write")) }
    }

    @Test fun `store keeps the latest snapshot and the log newest first`() = runTest {
        Store(":memory:").use { s ->
            assertNull(s.latestSnapshot("plimm", Platform.IOS))
            s.saveSnapshot(Store.Snapshot("plimm", Platform.IOS, "3.1.0", Instant.parse("2026-12-17T10:00:00Z"), Verdict.GO, false, "{}"))
            s.saveSnapshot(Store.Snapshot("plimm", Platform.IOS, "3.2.0", Instant.parse("2026-12-18T10:00:00Z"), Verdict.HOLD, true, "{}"))
            val latest = s.latestSnapshot("plimm", Platform.IOS)!!
            assertEquals("3.2.0", latest.version)
            assertEquals(Verdict.HOLD, latest.verdict)
            assertTrue(latest.waitingForData)
            s.log("plimm", Platform.IOS, Store.LogKind.CHECK, "first")
            s.log("plimm", null, Store.LogKind.ALERT, "second")
            s.log("other", null, Store.LogKind.ERROR, "third")
            assertEquals(listOf("second", "first"), s.recentLog("plimm", 10).map { it.message })
            assertEquals(3, s.recentLog(null, 10).size)
        }
    }

    @Test fun `token file is created once with owner-only permissions`() {
        val dir = Files.createTempDirectory("rw")
        val file = dir.resolve("sub/token")
        val first = TokenStore.load(file, env = emptyMap())
        assertTrue(first.createdNow)
        assertTrue(first.token.length >= 40)
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        val second = TokenStore.load(file, env = emptyMap())
        assertFalse(second.createdNow)
        assertEquals(first.token, second.token)
        val fromEnv = TokenStore.load(file, env = mapOf("RELEASE_WATCH_TOKEN" to "x".repeat(30)))
        assertTrue(fromEnv.fromEnv)
        assertFalse(TokenStore.matches(first.token, "wrong"))
        assertFalse(TokenStore.matches(first.token, null))
    }
}
