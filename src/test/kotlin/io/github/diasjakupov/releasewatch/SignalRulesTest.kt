package io.github.diasjakupov.releasewatch

import io.github.diasjakupov.releasewatch.config.BadWhen
import io.github.diasjakupov.releasewatch.config.SignalConfig
import io.github.diasjakupov.releasewatch.config.Thresholds
import io.github.diasjakupov.releasewatch.domain.CrashReading
import io.github.diasjakupov.releasewatch.domain.HealthInput
import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.domain.SignalReading
import io.github.diasjakupov.releasewatch.domain.SignalScope
import io.github.diasjakupov.releasewatch.domain.Verdict
import io.github.diasjakupov.releasewatch.domain.VersionCrashStats
import io.github.diasjakupov.releasewatch.health.HealthEvaluator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SignalRulesTest {
    private val evaluator = HealthEvaluator(Thresholds())
    private val rule = SignalConfig(name = "API errors", hold = 2.0, halt = 5.0, worseByHold = 1.0, worseByHalt = 3.0)

    private fun stats(version: String, cfu: Double, users: Long) = VersionCrashStats("$version (1)", version, "1", cfu, null, users, null)
    private val healthy = CrashReading("Crashlytics", stats("3.2.0", 99.8, 5000), stats("3.1.0", 99.7, 20000))

    private fun reading(value: Double?, samples: Double? = 1000.0, before: Double? = null, scope: SignalScope = SignalScope.VERSION) =
        SignalReading("API errors", "grafana", scope, "%", value, samples, "3.1.0", before, 1000.0)

    private fun judge(
        r: SignalReading, rule: SignalConfig = this.rule, crash: List<CrashReading> = listOf(healthy), crashExpected: Boolean = true,
    ) = evaluator.evaluate(Platform.ANDROID, HealthInput(crash, null, listOf(r), crashExpected), null, mapOf(rule.name to rule))

    @Test fun `a signal can HALT a release whose crashes look fine, and the reason names it`() {
        val r = judge(reading(6.1))
        assertEquals(Verdict.HALT, r.verdict)
        assertEquals("API errors 6.10% is at or above the halt line of 5% (Grafana)", r.reasons.single())
        assertEquals(mapOf("grafana: API errors" to Verdict.HALT), r.raisedBy)
    }

    @Test fun `a healthy signal keeps GO and is counted in the reason`() {
        val r = judge(reading(0.5, before = 0.4))
        assertEquals(Verdict.GO, r.verdict)
        assertEquals("Crash numbers and 1 other signal are inside every threshold", r.reasons.single())
        assertEquals(Verdict.GO, r.signals.single().verdict)
    }

    @Test fun `getting worse than the previous version counts below the fixed lines`() {
        val r = judge(reading(1.9, before = 0.4))
        assertEquals(Verdict.HOLD, r.verdict)
        assertEquals("API errors 1.90% is worse than on 3.1.0 (0.40%) (Grafana)", r.reasons.single())
    }

    @Test fun `bad_when below reads the lines the other way round`() {
        val below = SignalConfig(name = "API errors", badWhen = BadWhen.BELOW, hold = 90.0, halt = 80.0, worseByHold = 5.0)
        assertEquals(Verdict.HALT, judge(reading(79.0), below).verdict)
        assertEquals(Verdict.HOLD, judge(reading(91.0, before = 97.0), below).verdict)
        assertEquals(Verdict.GO, judge(reading(98.0, before = 91.0), below).verdict)
    }

    @Test fun `an outage that hits the previous version too is HOLD, not HALT`() {
        val r = judge(reading(30.0, before = 29.0))
        assertEquals(Verdict.HOLD, r.verdict)
        assertTrue(r.reasons.single().contains("held at HOLD because 3.1.0 is too (29%)"), r.reasons.toString())
    }

    @Test fun `far worse than an already bad previous version is still HALT`() {
        assertEquals(Verdict.HALT, judge(reading(30.0, before = 6.0)).verdict)
    }

    @Test fun `thin samples are reported but not judged`() {
        val r = judge(reading(50.0, samples = 12.0))
        assertEquals(Verdict.GO, r.verdict)
        assertNull(r.signals.single().verdict)
        assertEquals("only 12 samples so far, needs 200", r.signals.single().note)
    }

    @Test fun `a comparison with a previous version on thin samples is ignored`() {
        assertEquals(Verdict.GO, judge(reading(1.9, before = 0.0).copy(previousSamples = 3.0)).verdict)
    }

    @Test fun `without a sample count the release's users decide, and with neither HALT is capped at HOLD`() {
        assertEquals(Verdict.HALT, judge(reading(6.0, samples = null)).verdict)
        val few = CrashReading("Crashlytics", stats("3.2.0", 100.0, 50), null)
        assertTrue(judge(reading(6.0, samples = null), crash = listOf(few)).waitingForData)
        val alone = judge(reading(6.0, samples = null), crash = emptyList(), crashExpected = false)
        assertEquals(Verdict.HOLD, alone.verdict)
        assertFalse(alone.waitingForData)
    }

    @Test fun `an app-wide number is HOLD at most and says why`() {
        val r = judge(reading(3.0, samples = null, scope = SignalScope.APP), SignalConfig(name = "API errors", scope = SignalScope.APP, hold = 2.0))
        assertEquals(Verdict.HOLD, r.verdict)
        assertTrue(r.reasons.single().contains("may not be this release"), r.reasons.toString())
    }

    @Test fun `a missing number leaves GO alone unless the signal is required`() {
        val go = judge(reading(null))
        assertEquals(Verdict.GO, go.verdict)
        assertEquals("Not counted this time: API errors (Grafana)", go.reasons.last())
        assertTrue(go.nextAction.startsWith("Healthy as far as it could be read"), go.nextAction)
        val r = judge(reading(null), rule.copy(required = true))
        assertEquals(Verdict.HOLD, r.verdict)
        assertTrue(r.waitingForData)
        assertTrue(r.reasons.single().contains("required"), r.reasons.toString())
    }

    @Test fun `with no crash tool the signals alone can say GO, but not without a number`() {
        val go = judge(reading(0.1), crash = emptyList(), crashExpected = false)
        assertEquals(Verdict.GO, go.verdict)
        assertTrue(go.reasons.single().startsWith("No crash source is set up"), go.reasons.toString())
        assertTrue(judge(reading(null), crash = emptyList(), crashExpected = false).waitingForData)
    }

    @Test fun `a good signal does not cover for missing crash data`() {
        val r = judge(reading(0.1), crash = listOf(CrashReading("Crashlytics", null, null)))
        assertEquals(Verdict.HOLD, r.verdict)
        assertTrue(r.waitingForData)
    }

    @Test fun `a signal with enough samples HALTs even while crash data is thin`() {
        assertEquals(Verdict.HALT, judge(reading(9.0), crash = listOf(CrashReading("Crashlytics", stats("3.2.0", 100.0, 50), null))).verdict)
    }

    @Test fun `two crash tools are both judged and named`() {
        val bad = CrashReading("Sentry", stats("3.2.0", 97.0, 4000), null)
        val r = evaluator.evaluate(Platform.IOS, HealthInput(listOf(healthy, bad)))
        assertEquals(Verdict.HALT, r.verdict)
        assertTrue(r.reasons.first().endsWith("(Sentry)"), r.reasons.toString())
        assertEquals(mapOf("Sentry" to Verdict.HALT), r.raisedBy)
    }

    @Test fun `an app-wide number alone never gives a release GO`() {
        val app = SignalConfig(name = "Backend errors", scope = SignalScope.APP, hold = 2.0)
        val readings = listOf(reading(0.1, samples = 3.0), reading(0.1, samples = null, scope = SignalScope.APP).copy(name = "Backend errors"))
        val r = evaluator.evaluate(Platform.IOS, HealthInput(emptyList(), null, readings, crashExpected = false), null, listOf(rule, app).associateBy { it.name })
        assertEquals(Verdict.HOLD, r.verdict)
        assertTrue(r.waitingForData)
    }

    @Test fun `a crash source that could not be read is named in the GO`() {
        val r = evaluator.evaluate(Platform.IOS, HealthInput(listOf(healthy)), 20.0, silentSources = listOf("Sentry"))
        assertEquals(Verdict.GO, r.verdict)
        assertEquals("Not counted this time: Sentry", r.reasons.last())
        assertFalse(r.nextAction.contains("Safe to raise"))
    }

    @Test fun `no lines means reported only`() {
        val r = judge(reading(99.0), SignalConfig(name = "API errors"))
        assertEquals(Verdict.GO, r.verdict)
        assertEquals("reported only, no lines set", r.signals.single().note)
    }
}
