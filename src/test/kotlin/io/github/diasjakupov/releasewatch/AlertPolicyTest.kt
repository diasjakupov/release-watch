package io.github.diasjakupov.releasewatch

import io.github.diasjakupov.releasewatch.domain.HealthReport
import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.domain.ReleaseStatus
import io.github.diasjakupov.releasewatch.domain.Verdict
import io.github.diasjakupov.releasewatch.store.Store
import io.github.diasjakupov.releasewatch.watch.AlertPolicy
import io.github.diasjakupov.releasewatch.watch.AlertPolicy.Decision
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class AlertPolicyTest {
    private fun report(verdict: Verdict, waiting: Boolean = false, version: String = "3.2.0") =
        HealthReport("plimm", Platform.ANDROID, version, verdict, emptyList(), "", waiting, checkedAt = "now")

    private fun snap(verdict: Verdict, waiting: Boolean = false, version: String = "3.2.0") =
        Store.Snapshot("plimm", Platform.ANDROID, version, Instant.EPOCH, verdict, waiting, "{}")

    @Test fun `first HALT alerts`() = assertEquals(Decision.ALERT, AlertPolicy.decide(null, report(Verdict.HALT), true))
    @Test fun `same HALT twice does not repeat`() = assertEquals(Decision.NONE, AlertPolicy.decide(snap(Verdict.HALT), report(Verdict.HALT), true))
    @Test fun `HOLD to HALT escalates`() = assertEquals(Decision.ALERT, AlertPolicy.decide(snap(Verdict.HOLD), report(Verdict.HALT), true))
    @Test fun `waiting for data never alerts`() = assertEquals(Decision.NONE, AlertPolicy.decide(null, report(Verdict.HOLD, waiting = true), true))
    @Test fun `HALT to GO sends recovery when enabled`() = assertEquals(Decision.RECOVERY, AlertPolicy.decide(snap(Verdict.HALT), report(Verdict.GO), true))
    @Test fun `HALT to GO stays quiet when recovery is off`() = assertEquals(Decision.NONE, AlertPolicy.decide(snap(Verdict.HALT), report(Verdict.GO), false))
    @Test fun `a new version starts fresh`() = assertEquals(Decision.ALERT, AlertPolicy.decide(snap(Verdict.HALT, version = "3.1.0"), report(Verdict.HOLD), true))
    @Test fun `a HOLD that comes back soon after a HOLD is not repeated`() =
        assertEquals(Decision.NONE, AlertPolicy.decide(snap(Verdict.GO), report(Verdict.HOLD), true, recentWorst = Verdict.HOLD))
    @Test fun `a HALT always alerts, even soon after a HOLD`() =
        assertEquals(Decision.ALERT, AlertPolicy.decide(snap(Verdict.GO), report(Verdict.HALT), true, recentWorst = Verdict.HOLD))
    @Test fun `android is keyed by version code, so a changed label is the same release`() {
        val status = ReleaseStatus(app = "plimm", platform = Platform.ANDROID, version = "412 (3.2.0)", build = "412", state = "inProgress")
        val r = report(Verdict.HALT, version = "3.2.0").copy(status = status)
        assertEquals("build 412", AlertPolicy.versionKey(r))
        assertEquals(Decision.NONE, AlertPolicy.decide(snap(Verdict.HALT, version = "build 412"), r, true))
    }
    @Test fun `HALT to HOLD is not an escalation`() = assertEquals(Decision.NONE, AlertPolicy.decide(snap(Verdict.HALT), report(Verdict.HOLD), true))
}
