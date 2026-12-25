package io.github.diasjakupov.releasewatch

import io.github.diasjakupov.releasewatch.crashlytics.CrashlyticsApi
import io.github.diasjakupov.releasewatch.crashlytics.CrashlyticsSource
import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.domain.Versions
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CrashlyticsSourceTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-18T10:37:00Z"), ZoneOffset.UTC)

    private val versionsJson = """
        {"name":"projects/p/apps/a/reports/topVersions","groups":[
          {"version":{"displayVersion":"3.2.0","buildVersion":"412","displayName":"3.2.0 (412)"},
           "metrics":[{"crashFreeUsersPercentage":99.1,"totalUsersCount":"4000","impactedUsersCount":"36"}]},
          {"version":{"displayVersion":"3.2.0","buildVersion":"411","displayName":"3.2.0 (411)"},
           "metrics":[{"crashFreeUsersPercentage":98.1,"totalUsersCount":"1000","impactedUsersCount":"19"}]},
          {"version":{"displayVersion":"3.1.0","buildVersion":"400","displayName":"3.1.0 (400)"},
           "metrics":[{"crashFreeUsersPercentage":99.7,"totalUsersCount":"20000"}]},
          {"version":{"displayVersion":"3.0.9","buildVersion":"390","displayName":"3.0.9 (390)"},
           "metrics":[{"crashFreeUsersPercentage":99.0,"totalUsersCount":"300"}]}
        ]}
    """.trimIndent()

    private val issuesJson = """
        {"groups":[
          {"issue":{"id":"i1","title":"NullPointerException","subtitle":"CheckoutViewModel.pay","errorType":"FATAL",
                    "firstSeenVersion":"3.2.0","signals":[{"signal":"SIGNAL_FRESH"}],"uri":"https://console.firebase.google.com/x"},
           "metrics":[{"impactedUsersCount":"30","eventsCount":"44"}]},
          {"issue":{"id":"i2","title":"OOM","errorType":"FATAL"},"metrics":[{"impactedUsersCount":"90"}]}
        ]}
    """.trimIndent()

    private val server = FakeServer { req ->
        when {
            req.url.encodedPath.endsWith("/reports/topVersions") -> json(versionsJson)
            req.url.encodedPath.endsWith("/reports/topIssues") -> json(issuesJson)
            else -> json("""{"error":{"message":"nope"}}""", HttpStatusCode.NotFound)
        }
    }
    private val source = CrashlyticsSource(CrashlyticsApi(server.client, fakeTokens), clock)

    @Test fun `android picks the build and the previous version`() = runTest {
        val pair = source.versions("p", "a", Duration.ofHours(72), Platform.ANDROID, "3.2.0", "412")
        assertEquals("412", pair.current?.buildVersion)
        assertEquals(99.1, pair.current?.crashFreeUsers)
        assertEquals("3.1.0", pair.previous?.displayVersion)
        val call = server.seen.single()
        assertTrue(call.url.contains("filter.issue.errorTypes=FATAL"), call.url)
        assertTrue(call.url.contains("filter.interval.endTime=2026-12-18T10%3A00%3A00Z"), call.url)
        assertTrue(call.url.contains("filter.interval.startTime=2026-12-15T10%3A00%3A00Z"), call.url)
    }

    @Test fun `ios merges builds of one version weighted by users`() = runTest {
        val pair = source.versions("p", "a", Duration.ofHours(72), Platform.IOS, "3.2.0", null)
        val cur = assertNotNull(pair.current)
        assertEquals(5000, cur.totalUsers)
        assertEquals(98.9, cur.crashFreeUsers!!, 0.0001) // (99.1*4000 + 98.1*1000) / 5000
        assertEquals("3.1.0", pair.previous?.displayVersion)
    }

    @Test fun `no version given takes the newest`() = runTest {
        val pair = source.versions("p", "a", Duration.ofHours(72), Platform.ANDROID, null, null)
        assertEquals("412", pair.current?.buildVersion)
    }

    @Test fun `top issues are sorted by users and carry signals`() = runTest {
        val issues = source.topIssues("p", "a", Duration.ofHours(72), Platform.ANDROID, listOf("3.2.0 (412)"))
        assertEquals(listOf("i2", "i1"), issues.map { it.id })
        assertTrue(issues[1].isFresh)
        assertEquals(44, issues[1].events)
        assertTrue(server.seen.single().url.contains("filter.version.displayNames=3.2.0+%28412%29"), server.seen.single().url)
    }

    @Test fun `api error carries status and Google's message`() = runTest {
        val e = assertFailsWith<io.github.diasjakupov.releasewatch.google.ApiException> {
            CrashlyticsApi(server.client, fakeTokens).getIssue("p", "a", "missing")
        }
        assertEquals(404, e.status)
        assertTrue(e.message!!.contains("nope"))
    }

    @Test fun `version compare is numeric`() {
        assertTrue(Versions.compare("3.10.0", "3.9.9") > 0)
        assertTrue(Versions.compare("3.2", "3.2.1") < 0)
        assertEquals(0, Versions.compare("3.2.0", "3.2.0"))
    }

    @Test fun `stack lookup uses the project from the event name`() = runTest {
        val events = FakeServer { _ -> json("""{"events":[]}""") }
        CrashlyticsApi(events.client, fakeTokens).getEventStack("plimm-prod", "1:111:ios:bbb", "projects/123456/apps/1:111:ios:bbb/events/e1")
        val url = events.seen.single().url
        assertTrue(url.contains("/v1alpha/projects/123456/apps/1:111:ios:bbb/events:batchGet"), url)
    }
}
