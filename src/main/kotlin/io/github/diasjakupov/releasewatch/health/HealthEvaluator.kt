package io.github.diasjakupov.releasewatch.health

import io.github.diasjakupov.releasewatch.config.BadWhen
import io.github.diasjakupov.releasewatch.config.SignalConfig
import io.github.diasjakupov.releasewatch.config.Thresholds
import io.github.diasjakupov.releasewatch.domain.CrashReading
import io.github.diasjakupov.releasewatch.domain.HealthInput
import io.github.diasjakupov.releasewatch.domain.IssueSummary
import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.domain.PlayVitals
import io.github.diasjakupov.releasewatch.domain.SignalReading
import io.github.diasjakupov.releasewatch.domain.SignalScope
import io.github.diasjakupov.releasewatch.domain.Verdict
import java.util.Locale

/**
 * Rates one release GO, HOLD or HALT. Pure and deterministic: same input, same answer,
 * so alerts are explainable and the rules can be unit tested without any API.
 *
 * Every source adds findings, each naming where it came from, and the worst finding is the verdict.
 */
class HealthEvaluator(private val t: Thresholds) {

    data class Result(
        val verdict: Verdict,
        val reasons: List<String>,
        val nextAction: String,
        val waitingForData: Boolean,
        val newOrRegressed: List<IssueSummary>,
        /** The input's signals with their verdict and note filled in. */
        val signals: List<SignalReading> = emptyList(),
        val raisedBy: Map<String, Verdict> = emptyMap(),
    )

    fun evaluate(
        platform: Platform,
        input: HealthInput,
        rolloutPercent: Double? = null,
        rules: Map<String, SignalConfig> = emptyMap(),
        /** Crash sources that were set up but could not be read. */
        silentSources: List<String> = emptyList(),
    ): Result {
        val users = input.crash.mapNotNull { it.current?.totalUsers }.maxOrNull() ?: input.vitals?.distinctUsers
        val thinCrashData = users == null || users < t.minUsers

        val findings = mutableListOf<Finding>()
        val newOrRegressed = mutableListOf<IssueSummary>()
        for (reading in input.crash) {
            // Below min_users, rates and shares swing on one or two crashes, so only absolute counts
            // (a new issue hitting new_issue_users_hold users) may raise the verdict.
            val ownUsers = reading.current?.totalUsers ?: users
            val thin = ownUsers == null || ownUsers < t.minUsers
            if (!thin) findings += crashRates(reading)
            val fresh = reading.issues.filter { isNewOrRegressed(it, reading.current?.displayVersion) }
            newOrRegressed += fresh
            findings += fresh.mapNotNull { issueFinding(it, reading.source, ownUsers, thin) }
        }
        if (!thinCrashData) input.vitals?.let { findings += vitalsFindings(it) }

        val signals = input.signals.map { reading -> rules[reading.name]?.let { judge(reading, it, users) } ?: Judged(reading) }
        findings += signals.mapNotNull { it.finding }
        val judgedSignals = signals.count { it.reading.verdict != null }
        val judgedVersion = signals.any { it.reading.verdict != null && it.reading.scope == SignalScope.VERSION }

        val worst = findings.maxOfOrNull { it.verdict } ?: Verdict.GO
        // Thin data can't prove a release healthy, so GO becomes HOLD (waiting for data).
        val missing = signals.filter { rules[it.reading.name]?.required == true && it.reading.verdict == null }
        val waiting = worst == Verdict.GO && (missing.isNotEmpty() || if (input.crashExpected) thinCrashData else !judgedVersion)
        val verdict = if (waiting) Verdict.HOLD else worst

        // A GO that rests on fewer sources than were set up has to say so, or an outage of one reads as health.
        val silent = silentSources + signals
            .filter { it.reading.verdict == null && rules[it.reading.name]?.hasLines == true && it !in missing }
            .map { "${it.reading.name} (${it.reading.sourceLabel()})" }

        val noCrashData = input.crash.all { it.current == null } && input.vitals == null
        val reasons = when {
            findings.isNotEmpty() -> findings.sortedByDescending { it.verdict.severity }.map { it.text }
            waiting -> buildList {
                when {
                    !input.crashExpected && !judgedVersion -> add("No signal has enough data for this version yet")
                    !input.crashExpected -> Unit
                    noCrashData -> add("No crash data for this version yet")
                    thinCrashData -> add("Only ${users ?: 0} users on this version so far; need ${t.minUsers} to judge it")
                }
                missing.forEach { add("${it.reading.name} is required and has no usable number yet (${it.reading.sourceLabel()})") }
            }
            judgedSignals == 0 -> listOf("Crash numbers are inside every threshold")
            input.crashExpected -> listOf("Crash numbers and ${count(judgedSignals)} are inside every threshold")
            else -> listOf("No crash source is set up; ${if (judgedSignals == 1) "the one signal is" else "all $judgedSignals signals are"} inside every threshold")
        }
        return Result(
            verdict = verdict,
            reasons = if (silent.isEmpty()) reasons else reasons + "Not counted this time: ${silent.joinToString()}",
            nextAction = if (verdict == Verdict.GO && silent.isNotEmpty()) {
                "Healthy as far as it could be read. Get the missing reading before you raise the rollout."
            } else {
                nextAction(platform, verdict, waiting, noCrashData && input.crashExpected, rolloutPercent)
            },
            waitingForData = waiting,
            newOrRegressed = newOrRegressed,
            signals = signals.map { it.reading },
            raisedBy = findings.groupBy { it.source }.mapValues { (_, all) -> all.maxOf { it.verdict } },
        )
    }

    private fun crashRates(reading: CrashReading): List<Finding> = buildList {
        val cfu = reading.current?.crashFreeUsers ?: return@buildList
        val by = reading.source
        when {
            cfu < t.crashFreeUsersHalt -> add(Finding(Verdict.HALT, "Crash-free users ${pct(cfu)} is below the halt line of ${pct(t.crashFreeUsersHalt)} ($by)", by))
            cfu < t.crashFreeUsersHold -> add(Finding(Verdict.HOLD, "Crash-free users ${pct(cfu)} is below the hold line of ${pct(t.crashFreeUsersHold)} ($by)", by))
        }
        val previous = reading.previous ?: return@buildList
        val before = previous.crashFreeUsers ?: return@buildList
        val drop = before - cfu
        val verdict = when {
            drop >= t.regressionHaltPp -> Verdict.HALT
            drop >= t.regressionHoldPp -> Verdict.HOLD
            else -> return@buildList
        }
        add(Finding(verdict, "Crash-free users fell ${pp(drop)} versus ${previous.displayVersion} (${pct(before)} to ${pct(cfu)}) ($by)", by))
    }

    private fun vitalsFindings(v: PlayVitals): List<Finding> = listOfNotNull(
        playRate("crash", v.userPerceivedCrashRate, t.playCrashRateHold, t.playCrashRateHalt),
        playRate("ANR", v.userPerceivedAnrRate, t.playAnrRateHold, t.playAnrRateHalt),
    )

    private fun playRate(what: String, rate: Double?, hold: Double, halt: Double): Finding? = when {
        rate == null -> null
        rate >= halt -> Finding(Verdict.HALT, "Play user-perceived $what rate ${pct(rate)} is at or above ${pct(halt)}", PLAY_VITALS)
        rate >= hold -> Finding(Verdict.HOLD, "Play user-perceived $what rate ${pct(rate)} is at or above ${pct(hold)}", PLAY_VITALS)
        else -> null
    }

    private fun issueFinding(issue: IssueSummary, source: String, users: Long?, thin: Boolean): Finding? {
        val hit = issue.impactedUsers ?: 0
        val share = if (users != null && users > 0) hit * 100.0 / users else null
        val label = "${if (issue.isRegressed) "Regressed" else "New"} ${issue.errorType ?: "crash"} \"${issue.title}\" hits $hit users"
        return when {
            !thin && share != null && share >= t.newIssueShareHalt -> Finding(Verdict.HALT, "$label (${pct(share)} of this version) ($source)", source)
            hit >= t.newIssueUsersHold -> Finding(Verdict.HOLD, "$label ($source)", source)
            else -> null
        }
    }

    private fun isNewOrRegressed(issue: IssueSummary, version: String?): Boolean =
        issue.errorType != "NON_FATAL" && (issue.isRegressed || issue.isFresh || (version != null && issue.firstSeenVersion == version))

    private class Judged(val reading: SignalReading, val finding: Finding? = null)

    /**
     * One signal against its own lines. Not judged on thin data. When nothing says how thin the data is,
     * and for app-wide numbers, HOLD is the most it can say.
     */
    private fun judge(r: SignalReading, rule: SignalConfig, users: Long?): Judged {
        val value = r.value ?: return Judged(r)
        if (!rule.hasLines) {
            return Judged(r.copy(note = "reported only, no lines set"))
        }
        val enough = rule.minSamples ?: t.minUsers.toDouble()
        val basis = r.samples ?: users?.toDouble()?.takeIf { r.scope == SignalScope.VERSION }
        if (basis != null && basis < enough) {
            return Judged(r.copy(note = "only ${num(basis)} ${if (r.samples != null) "samples" else "users"} so far, needs ${num(enough)}"))
        }

        val sign = if (rule.badWhen == BadWhen.ABOVE) 1 else -1
        fun crosses(line: Double?) = line != null && (value - line) * sign >= 0
        val before = r.previousValue?.takeIf { r.previousSamples == null || r.previousSamples >= enough }
        val worse = before?.let { (value - it) * sign }
        fun grew(line: Double?) = worse != null && line != null && worse >= line

        val side = if (rule.badWhen == BadWhen.ABOVE) "at or above" else "at or below"
        val shown = "${r.name} ${amount(value, r.unit)}"
        val byLine = when {
            crosses(rule.halt) -> Verdict.HALT to "$shown is $side the halt line of ${amount(rule.halt!!, r.unit)}"
            crosses(rule.hold) -> Verdict.HOLD to "$shown is $side the hold line of ${amount(rule.hold!!, r.unit)}"
            else -> null
        }
        val byChange = when {
            grew(rule.worseByHalt) -> Verdict.HALT
            grew(rule.worseByHold) -> Verdict.HOLD
            else -> null
        }?.let { it to "$shown is worse than on ${r.previousVersion ?: "the previous version"} (${amount(before!!, r.unit)})" }
        val hit = listOfNotNull(byLine, byChange).maxByOrNull { it.first.severity } ?: return Judged(r.copy(verdict = Verdict.GO))

        val source = r.sourceLabel()
        return when {
            r.scope == SignalScope.APP ->
                Judged(r.copy(verdict = Verdict.HOLD), Finding(Verdict.HOLD, "${hit.second} across the whole app, which may not be this release ($source)", r.key))
            // An outage hits every version alike. Halting this one would fix nothing.
            hit.first == Verdict.HALT && byChange?.first != Verdict.HALT && before != null && (before - rule.halt!!) * sign >= 0 ->
                Judged(
                    r.copy(verdict = Verdict.HOLD, note = "capped at HOLD: the previous version is past the halt line too"),
                    Finding(
                        Verdict.HOLD,
                        "${hit.second}, held at HOLD because ${r.previousVersion ?: "the previous version"} is too (${amount(before, r.unit)}) ($source)",
                        r.key,
                    ),
                )
            hit.first == Verdict.HALT && basis == null ->
                Judged(
                    r.copy(verdict = Verdict.HOLD, note = "capped at HOLD: nothing says how many samples this is based on"),
                    Finding(Verdict.HOLD, "${hit.second}, held at HOLD because the sample size is unknown ($source)", r.key),
                )
            else -> Judged(r.copy(verdict = hit.first), Finding(hit.first, "${hit.second} ($source)", r.key))
        }
    }

    private data class Finding(val verdict: Verdict, val text: String, val source: String)

    private fun SignalReading.sourceLabel() = source.replaceFirstChar { it.uppercase() }
    private fun count(n: Int) = if (n == 1) "1 other signal" else "$n other signals"
    private fun pct(v: Double) = String.format(Locale.ROOT, "%.2f%%", v)
    private fun pp(v: Double) = String.format(Locale.ROOT, "%.2f pp", v)
    private fun num(v: Double) = if (v % 1.0 == 0.0) v.toLong().toString() else String.format(Locale.ROOT, "%.2f", v)
    private fun amount(v: Double, unit: String) = num(v) + if (unit == "%") "%" else if (unit.isEmpty()) "" else " $unit"

    companion object {
        const val PLAY_VITALS = "Play vitals"

        fun nextAction(platform: Platform, verdict: Verdict, waiting: Boolean = false, noCrashData: Boolean = false, rollout: Double? = null): String = when {
            waiting && noCrashData -> "Keep the rollout where it is until crash data arrives."
            waiting -> "Keep the rollout where it is until more users have this version."
            verdict == Verdict.HALT && platform == Platform.ANDROID ->
                "Halt the Play rollout: call halt_rollout with confirm=true, or Play Console > Release > Halt rollout."
            verdict == Verdict.HALT && platform == Platform.IOS ->
                "Pause the phased release: call pause_phased_release with confirm=true, or App Store Connect > the version > Pause Phased Release. If the release is already at 100%, ship a fix."
            verdict == Verdict.HOLD -> "Don't increase the rollout. Look at the reasons listed and check again after the next run."
            rollout != null && rollout < 100.0 -> "Healthy. Safe to raise the rollout when you're ready."
            else -> "Healthy. Nothing to do."
        }
    }
}
