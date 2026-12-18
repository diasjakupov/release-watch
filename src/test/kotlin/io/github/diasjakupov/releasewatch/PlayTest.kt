package io.github.diasjakupov.releasewatch

import io.github.diasjakupov.releasewatch.play.PlayReportingApi
import io.github.diasjakupov.releasewatch.play.PlayVitalsSource
import io.github.diasjakupov.releasewatch.play.Track
import io.github.diasjakupov.releasewatch.play.TrackRelease
import io.github.diasjakupov.releasewatch.release.ReleaseActions
import io.github.diasjakupov.releasewatch.release.ReleaseService
import io.github.diasjakupov.releasewatch.google.ApiJson
import io.ktor.http.HttpMethod
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlayTest {
    @Test fun `vitals are user-weighted and turned into percent`() = runTest {
        val server = FakeServer { req ->
            when {
                req.method == HttpMethod.Get -> json("""{"freshnessInfo":{"freshnesses":[
                    {"aggregationPeriod":"HOURLY","latestEndTime":{"year":2026,"month":12,"day":18,"hours":3}},
                    {"aggregationPeriod":"DAILY","latestEndTime":{"year":2026,"month":12,"day":17}}]}}""")
                req.url.encodedPath.contains("crashRateMetricSet") -> json("""{"rows":[
                    {"startTime":{"year":2026,"month":12,"day":15},"dimensions":[{"dimension":"versionCode","int64Value":"412"}],
                     "metrics":[{"metric":"userPerceivedCrashRate","decimalValue":{"value":"0.01"}},{"metric":"distinctUsers","decimalValue":{"value":"1000"}}]},
                    {"startTime":{"year":2026,"month":12,"day":16},"dimensions":[{"dimension":"versionCode","int64Value":"412"}],
                     "metrics":[{"metric":"userPerceivedCrashRate","decimalValue":{"value":"0.004"}},{"metric":"distinctUsers","decimalValue":{"value":"3000"}}]}
                    ]}""")
                else -> json("""{"rows":[]}""")
            }
        }
        val v = PlayVitalsSource(PlayReportingApi(server.client, fakeTokens)).vitals("app.plimm", "412")
        assertEquals(0.55, v.userPerceivedCrashRate!!, 1e-9) // (1.0*1000 + 0.4*3000)/4000
        assertEquals(null, v.userPerceivedAnrRate)
        assertEquals(3000, v.distinctUsers)
        assertEquals(listOf("2026-12-15", "2026-12-16"), v.days)
        val query = server.seen.first { it.method == "POST" }
        assertTrue(query.body!!.contains("\"filter\":\"versionCode = 412\""), query.body)
        assertTrue(query.body!!.contains("America/Los_Angeles"), query.body)
    }

    private val trackJson = ApiJson.parseToJsonElement("""
        {"track":"production","releases":[
          {"name":"3.1.0","versionCodes":["400"],"status":"completed","releaseNotes":[{"language":"en-US","text":"Fixes"}]},
          {"name":"3.2.0","versionCodes":["412"],"status":"inProgress","userFraction":0.2,"countryTargeting":{"countries":["KZ"]}}
        ]}
    """.trimIndent()).jsonObject

    @Test fun `status picks the staged release over the completed one`() {
        val track = ApiJson.decodeFromJsonElement(Track.serializer(), trackJson)
        val status = ReleaseService.androidStatusFrom("plimm", "production", track)
        assertEquals("3.2.0", status.version)
        assertEquals("412", status.build)
        assertEquals(20.0, status.rolloutPercent!!, 1e-9)
        assertEquals(listOf("3.1.0 (completed)"), status.otherReleases)
    }

    @Test fun `completed-only track reports 100 percent`() {
        val status = ReleaseService.androidStatusFrom("plimm", "production",
            Track("production", listOf(TrackRelease(name = "3.1.0", versionCodes = listOf("400"), status = "completed"))))
        assertEquals(100.0, status.rolloutPercent)
    }

    @Test fun `halt keeps every other field`() {
        val (updated, text) = ReleaseActions.haltTrack(trackJson)
        val staged = updated["releases"]!!.jsonArray[1].jsonObject
        assertEquals("halted", staged["status"]!!.jsonPrimitive.content)
        assertEquals("0.2", staged["userFraction"]!!.jsonPrimitive.content)
        assertTrue(staged.containsKey("countryTargeting"))
        assertTrue(updated["releases"]!!.jsonArray[0].jsonObject.containsKey("releaseNotes"))
        assertEquals("halt the rollout of 3.2.0 (412) at 20%", text)
    }

    @Test fun `halt with nothing rolling out refuses`() {
        val (halted, _) = ReleaseActions.haltTrack(trackJson)
        assertFailsWith<ReleaseActions.NothingToChange> { ReleaseActions.haltTrack(halted) }
    }

    @Test fun `set fraction resumes a halted release`() {
        val (halted, _) = ReleaseActions.haltTrack(trackJson)
        val (updated, text) = ReleaseActions.setFractionTrack(halted, 50.0)
        val staged = updated["releases"]!!.jsonArray[1].jsonObject
        assertEquals("inProgress", staged["status"]!!.jsonPrimitive.content)
        assertEquals("0.5", staged["userFraction"]!!.jsonPrimitive.content)
        assertTrue(text.contains("from 20% to 50%") && text.contains("resumes"), text)
    }

    @Test fun `100 percent completes and drops the old completed release`() {
        val (updated, _) = ReleaseActions.setFractionTrack(trackJson, 100.0)
        val releases = updated["releases"]!!.jsonArray.map { it.jsonObject }
        assertEquals(1, releases.size)
        assertEquals("completed", releases[0]["status"]!!.jsonPrimitive.content)
        assertFalse(releases[0].containsKey("userFraction"))
    }

    @Suppress("unused") private val keep: JsonObject = trackJson
}
