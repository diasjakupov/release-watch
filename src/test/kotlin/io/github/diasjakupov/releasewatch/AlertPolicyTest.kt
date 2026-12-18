package io.github.diasjakupov.releasewatch

import io.github.diasjakupov.releasewatch.domain.HealthReport
import io.github.diasjakupov.releasewatch.domain.Platform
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
    @Test fun `HALT to HOLD is not an escalation`() = assertEquals(Decision.NONE, AlertPolicy.decide(snap(Verdict.HALT), report(Verdict.HOLD), true))
}
