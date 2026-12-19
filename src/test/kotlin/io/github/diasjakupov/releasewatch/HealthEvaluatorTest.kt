package io.github.diasjakupov.releasewatch

import io.github.diasjakupov.releasewatch.config.Thresholds
import io.github.diasjakupov.releasewatch.domain.HealthInput
import io.github.diasjakupov.releasewatch.domain.IssueSummary
import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.domain.PlayVitals
import io.github.diasjakupov.releasewatch.domain.Verdict
import io.github.diasjakupov.releasewatch.domain.VersionCrashStats
import io.github.diasjakupov.releasewatch.health.HealthEvaluator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HealthEvaluatorTest {
    private val evaluator = HealthEvaluator(Thresholds())

    private fun stats(version: String, cfu: Double, users: Long) =
        VersionCrashStats("$version (1)", version, "1", cfu, null, users, null)

    @Test fun `healthy release is GO`() {
        val r = evaluator.evaluate(Platform.ANDROID, HealthInput(stats("3.2.0", 99.8, 5000), stats("3.1.0", 99.7, 20000)), 20.0)
        assertEquals(Verdict.GO, r.verdict)
        assertFalse(r.waitingForData)
        assertTrue(r.nextAction.contains("raise"))
    }

    @Test fun `crash-free users below halt line is HALT with halt_rollout advice on Android`() {
        val r = evaluator.evaluate(Platform.ANDROID, HealthInput(stats("3.2.0", 97.5, 5000), null))
        assertEquals(Verdict.HALT, r.verdict)
        assertTrue(r.nextAction.contains("halt_rollout"))
    }

    @Test fun `iOS HALT points at pause_phased_release`() {
        val r = evaluator.evaluate(Platform.IOS, HealthInput(stats("3.2.0", 97.5, 5000), null))
        assertTrue(r.nextAction.contains("pause_phased_release"))
    }

    @Test fun `drop versus previous version over hold line is HOLD`() {
        val r = evaluator.evaluate(Platform.ANDROID, HealthInput(stats("3.2.0", 99.4, 5000), stats("3.1.0", 99.8, 20000)))
        assertEquals(Verdict.HOLD, r.verdict)
        assertTrue(r.reasons.first().contains("fell 0.40 pp"), r.reasons.toString())
    }

    @Test fun `few users means HOLD waiting for data`() {
        val r = evaluator.evaluate(Platform.ANDROID, HealthInput(stats("3.2.0", 100.0, 50), null))
        assertEquals(Verdict.HOLD, r.verdict)
        assertTrue(r.waitingForData)
    }

    @Test fun `few users ignores rates, one crash among 20 users is still waiting for data`() {
        val r = evaluator.evaluate(Platform.ANDROID, HealthInput(stats("3.2.0", 95.0, 20), null))
        assertEquals(Verdict.HOLD, r.verdict)
        assertTrue(r.waitingForData)
    }

    @Test fun `few users still HOLDs on a new issue that hits enough users`() {
        val issues = listOf(IssueSummary("a", "NPE in Checkout", errorType = "FATAL", impactedUsers = 12, firstSeenVersion = "3.2.0"))
        val r = evaluator.evaluate(Platform.ANDROID, HealthInput(stats("3.2.0", 90.0, 120), null, issues))
        assertEquals(Verdict.HOLD, r.verdict)
        assertFalse(r.waitingForData)
        assertEquals(1, r.reasons.size)
        assertTrue(r.reasons.first().startsWith("New"), r.reasons.toString())
    }

    @Test fun `no data at all is HOLD waiting`() {
        val r = evaluator.evaluate(Platform.IOS, HealthInput(null, null))
        assertEquals(Verdict.HOLD, r.verdict)
        assertTrue(r.waitingForData)
    }

    @Test fun `new fatal issue hitting a big share is HALT, non-fatal is ignored`() {
        val issues = listOf(
            IssueSummary("a", "NPE in Checkout", errorType = "FATAL", impactedUsers = 80, firstSeenVersion = "3.2.0"),
            IssueSummary("b", "Logged warning", errorType = "NON_FATAL", impactedUsers = 4000, signals = listOf("SIGNAL_FRESH")),
        )
        val r = evaluator.evaluate(Platform.ANDROID, HealthInput(stats("3.2.0", 99.6, 5000), null, issues))
        assertEquals(Verdict.HALT, r.verdict)
        assertEquals(listOf("a"), r.newOrRegressed.map { it.id })
    }

    @Test fun `new issue with a few users is HOLD`() {
        val issues = listOf(IssueSummary("a", "ANR in sync", errorType = "ANR", impactedUsers = 12, signals = listOf("SIGNAL_REGRESSED")))
        val r = evaluator.evaluate(Platform.ANDROID, HealthInput(stats("3.2.0", 99.9, 5000), null, issues))
        assertEquals(Verdict.HOLD, r.verdict)
        assertTrue(r.reasons.first().startsWith("Regressed"))
    }

    @Test fun `play bad-behaviour rates trigger HALT`() {
        val vitals = PlayVitals("412", userPerceivedCrashRate = 1.2, userPerceivedAnrRate = 0.1, distinctUsers = 3000)
        val r = evaluator.evaluate(Platform.ANDROID, HealthInput(null, null, vitals = vitals))
        assertEquals(Verdict.HALT, r.verdict)
    }
}
