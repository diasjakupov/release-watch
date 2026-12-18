package io.github.diasjakupov.releasewatch

import io.github.diasjakupov.releasewatch.appstore.AppStoreConnectApi
import io.github.diasjakupov.releasewatch.play.PlayPublisherApi
import io.github.diasjakupov.releasewatch.release.ReleaseActions
import io.github.diasjakupov.releasewatch.release.ReleaseService
import io.github.diasjakupov.releasewatch.store.Store
import io.ktor.http.HttpMethod
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReleaseActionsTest {
    private val store = Store(":memory:")
    @AfterTest fun close() = store.close()

    private val play = FakeServer { req ->
        val path = req.url.encodedPath
        when {
            req.method == HttpMethod.Post && path.endsWith("/edits") -> json("""{"id":"e1"}""")
            req.method == HttpMethod.Get && path.endsWith("/tracks/production") -> json(
                """{"track":"production","releases":[{"name":"3.2.0","versionCodes":["412"],"status":"inProgress","userFraction":0.1}]}""")
            req.method == HttpMethod.Put -> json("""{"track":"production"}""")
            path.endsWith(":commit") -> json("""{"id":"e1"}""")
            req.method == HttpMethod.Delete -> json("{}")
            else -> json("""{"error":{"message":"unexpected"}}""", io.ktor.http.HttpStatusCode.BadRequest)
        }
    }

    private val asc = FakeServer { req ->
        when (req.method) {
            HttpMethod.Get -> json("""{"data":[{"id":"v1","attributes":{"versionString":"3.2.0","appVersionState":"READY_FOR_DISTRIBUTION","createdDate":"2026-12-10T00:00:00Z"},
                "relationships":{"appStoreVersionPhasedRelease":{"data":{"type":"appStoreVersionPhasedReleases","id":"pr1"}}}}],
                "included":[{"type":"appStoreVersionPhasedReleases","id":"pr1","attributes":{"phasedReleaseState":"ACTIVE","currentDayNumber":3}}]}""")
            else -> json("""{"data":{"type":"appStoreVersionPhasedReleases","id":"pr1","attributes":{"phasedReleaseState":"PAUSED"}}}""")
        }
    }

    private fun actions(allowWrites: Boolean): ReleaseActions {
        val config = testConfig(allowWrites)
        val publisher = PlayPublisherApi(play.client, fakeTokens)
        val appStore = AppStoreConnectApi(asc.client, fakeTokens)
        val service = ReleaseService(config, null, null, publisher, appStore)
        return ReleaseActions(config, service, publisher, appStore, store)
    }

    @Test fun `writes off refuses without calling Play`() = runTest {
        val r = actions(allowWrites = false).haltRollout("plimm", confirm = true)
        assertTrue(r.done.isEmpty())
        assertTrue(r.needsHuman.single().contains("allow_writes"))
        assertTrue(play.seen.isEmpty())
        assertEquals("WRITE", store.recentLog("plimm", 5).single().kind.name)
    }

    @Test fun `without confirm it previews and commits nothing`() = runTest {
        val r = actions(allowWrites = true).setRolloutPercentage("plimm", 50.0, confirm = false)
        assertTrue(r.waitingForYes.single().contains("from 10% to 50%"), r.toString())
        assertTrue(play.seen.none { it.url.endsWith(":commit") })
        assertTrue(play.seen.any { it.method == "DELETE" }, "the preview edit must be deleted")
    }

    @Test fun `with confirm it updates and commits`() = runTest {
        val r = actions(allowWrites = true).haltRollout("plimm", confirm = true)
        assertTrue(r.done.single().contains("halt the rollout of 3.2.0 (412) at 10%"), r.toString())
        val put = play.seen.single { it.method == "PUT" }
        assertTrue(put.body!!.contains("\"status\":\"halted\""), put.body)
        assertEquals(1, play.seen.count { it.url.endsWith(":commit") })
        assertTrue(store.recentLog("plimm", 5).first().message.startsWith("halt_rollout done"))
    }

    @Test fun `phased release pause sends PAUSED only with confirm`() = runTest {
        val a = actions(allowWrites = true)
        val preview = a.pausePhasedRelease("plimm", confirm = false)
        assertTrue(preview.waitingForYes.single().contains("pause the phased release of Plimm iOS 3.2.0 (day 3)"), preview.toString())
        assertTrue(asc.seen.none { it.method == "PATCH" })
        val done = a.pausePhasedRelease("plimm", confirm = true)
        assertEquals(1, done.done.size)
        val patch = asc.seen.single { it.method == "PATCH" }
        assertTrue(patch.url.endsWith("/appStoreVersionPhasedReleases/pr1"))
        assertTrue(patch.body!!.contains("\"phasedReleaseState\":\"PAUSED\"") && patch.body!!.contains("\"type\":\"appStoreVersionPhasedReleases\""), patch.body)
    }

    @Test fun `resume when already active says there is nothing to change`() = runTest {
        val r = actions(allowWrites = true).resumePhasedRelease("plimm", confirm = true)
        assertTrue(r.needsHuman.single().contains("is ACTIVE, not PAUSED"), r.toString())
    }

    @Test fun `missing App Store key is blocked on a credential`() = runTest {
        val config = testConfig(allowWrites = true)
        val service = ReleaseService(config, null, null, null, null)
        val r = ReleaseActions(config, service, null, null, store).pausePhasedRelease("plimm", confirm = true)
        assertTrue(r.blockedOnCredential.single().contains("App Store Connect"))
    }
}
