package io.github.diasjakupov.releasewatch

import io.github.diasjakupov.releasewatch.alerts.AlertMessage
import io.github.diasjakupov.releasewatch.alerts.Notifier
import io.github.diasjakupov.releasewatch.crashlytics.CrashlyticsApi
import io.github.diasjakupov.releasewatch.crashlytics.CrashlyticsSource
import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.domain.Verdict
import io.github.diasjakupov.releasewatch.release.ReleaseService
import io.github.diasjakupov.releasewatch.store.Store
import io.github.diasjakupov.releasewatch.watch.Watcher
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WatcherTest {
    private var crashlyticsUp = true

    private val haltJson = """
        {"groups":[
          {"version":{"displayVersion":"3.2.0","buildVersion":"50","displayName":"3.2.0 (50)"},
           "metrics":[{"crashFreeUsersPercentage":97.0,"totalUsersCount":"5000"}]}
        ]}
    """.trimIndent()

    private val server = FakeServer { req ->
        when {
            !crashlyticsUp -> json("""{"error":{"message":"backend down"}}""", HttpStatusCode.ServiceUnavailable)
            req.url.encodedPath.endsWith("/reports/topVersions") -> json(haltJson)
            req.url.encodedPath.endsWith("/reports/topIssues") -> json("""{"groups":[]}""")
            else -> json("""{"error":{"message":"nope"}}""", HttpStatusCode.NotFound)
        }
    }

    private class FakeNotifier : Notifier {
        override val name = "fake"
        var up = true
        val sent = mutableListOf<AlertMessage>()
        override suspend fun send(message: AlertMessage) {
            if (!up) error("channel down")
            sent += message
        }
    }

    private val config = testConfig().let { c -> c.copy(apps = c.apps.map { it.copy(android = null) }) }
    private val service = ReleaseService(config, CrashlyticsSource(CrashlyticsApi(server.client, fakeTokens)), null, null, null)

    @Test fun `a check where every source failed records no verdict`() = runTest {
        Store(":memory:").use { store ->
            val watcher = Watcher(config, service, store, emptyList())
            crashlyticsUp = false
            val outcome = watcher.checkAll().single()
            assertNull(outcome.verdict)
            assertTrue(outcome.error!!.contains("no crash data"), outcome.error)
            assertNull(store.latestSnapshot("plimm", Platform.IOS))
        }
    }

    @Test fun `an alert no channel accepted is sent again on the next check`() = runTest {
        Store(":memory:").use { store ->
            val notifier = FakeNotifier()
            val watcher = Watcher(config, service, store, listOf(notifier))
            notifier.up = false
            val first = watcher.checkAll().single()
            assertEquals(Verdict.HALT, first.verdict)
            assertFalse(first.alerted)
            assertNull(store.latestSnapshot("plimm", Platform.IOS))

            notifier.up = true
            val second = watcher.checkAll().single()
            assertTrue(second.alerted)
            assertEquals(1, notifier.sent.size)
            assertEquals(Verdict.HALT, store.latestSnapshot("plimm", Platform.IOS)!!.verdict)

            val third = watcher.checkAll().single()
            assertFalse(third.alerted)
            assertEquals(1, notifier.sent.size)
        }
    }
}
