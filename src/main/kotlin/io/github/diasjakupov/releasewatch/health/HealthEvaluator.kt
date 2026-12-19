package io.github.diasjakupov.releasewatch.health

import io.github.diasjakupov.releasewatch.config.Thresholds
import io.github.diasjakupov.releasewatch.domain.HealthInput
import io.github.diasjakupov.releasewatch.domain.IssueSummary
import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.domain.Verdict
import java.util.Locale

/**
 * Rates one release GO, HOLD or HALT. Pure and deterministic: same input, same answer,
 * so alerts are explainable and the rules can be unit tested without any API.
 */
class HealthEvaluator(private val t: Thresholds) {

    data class Result(
        val verdict: Verdict,
        val reasons: List<String>,
        val nextAction: String,
        val waitingForData: Boolean,
        val newOrRegressed: List<IssueSummary>,
    )

    fun evaluate(platform: Platform, input: HealthInput, rolloutPercent: Double? = null): Result {
        val findings = mutableListOf<Finding>()
        val current = input.current

        val users = current?.totalUsers ?: input.vitals?.distinctUsers
        val waitingForData = users == null || users < t.minUsers

        if (current != null) {
            current.crashFreeUsers?.let { cfu ->
                when {
                    cfu < t.crashFreeUsersHalt -> findings += Finding(Verdict.HALT, "Crash-free users ${pct(cfu)} is below the halt line of ${pct(t.crashFreeUsersHalt)}")
                    cfu < t.crashFreeUsersHold -> findings += Finding(Verdict.HOLD, "Crash-free users ${pct(cfu)} is below the hold line of ${pct(t.crashFreeUsersHold)}")
                }
                val prev = input.previous?.crashFreeUsers
                if (prev != null) {
                    val drop = prev - cfu
                    when {
                        drop >= t.regressionHaltPp -> findings += Finding(Verdict.HALT, "Crash-free users fell ${pp(drop)} versus ${input.previous.displayVersion} (${pct(prev)} to ${pct(cfu)})")
                        drop >= t.regressionHoldPp -> findings += Finding(Verdict.HOLD, "Crash-free users fell ${pp(drop)} versus ${input.previous.displayVersion} (${pct(prev)} to ${pct(cfu)})")
                    }
                }
            }
        }

        input.vitals?.let { v ->
            v.userPerceivedCrashRate?.let { rate ->
                when {
                    rate >= t.playCrashRateHalt -> findings += Finding(Verdict.HALT, "Play user-perceived crash rate ${pct(rate)} is at or above ${pct(t.playCrashRateHalt)}")
                    rate >= t.playCrashRateHold -> findings += Finding(Verdict.HOLD, "Play user-perceived crash rate ${pct(rate)} is at or above ${pct(t.playCrashRateHold)}")
                }
            }
            v.userPerceivedAnrRate?.let { rate ->
                when {
                    rate >= t.playAnrRateHalt -> findings += Finding(Verdict.HALT, "Play user-perceived ANR rate ${pct(rate)} is at or above ${pct(t.playAnrRateHalt)}")
                    rate >= t.playAnrRateHold -> findings += Finding(Verdict.HOLD, "Play user-perceived ANR rate ${pct(rate)} is at or above ${pct(t.playAnrRateHold)}")
                }
            }
        }

        val newOrRegressed = input.issues.filter { issue ->
            issue.errorType != "NON_FATAL" && (issue.isRegressed || issue.isFresh || isFirstSeenIn(issue, current?.displayVersion))
        }
        for (issue in newOrRegressed) {
            val hit = issue.impactedUsers ?: 0
            val share = if (users != null && users > 0) hit * 100.0 / users else null
            val label = if (issue.isRegressed) "Regressed" else "New"
            when {
                // The share is noise below min_users, so then only the user count below applies.
                !waitingForData && share != null && share >= t.newIssueShareHalt ->
                    findings += Finding(Verdict.HALT, "$label ${issue.errorType ?: "crash"} \"${issue.title}\" hits $hit users (${pct(share)} of this version)")
                hit >= t.newIssueUsersHold ->
                    findings += Finding(Verdict.HOLD, "$label ${issue.errorType ?: "crash"} \"${issue.title}\" hits $hit users", countBased = true)
            }
        }

        if (current == null && input.vitals == null) {
            return Result(
                verdict = Verdict.HOLD,
                reasons = listOf("No crash data for this version yet"),
                nextAction = "Keep the rollout where it is until crash data arrives.",
                waitingForData = true,
                newOrRegressed = newOrRegressed,
            )
        }

        // Below min_users, rates and shares swing on one or two crashes, so only absolute counts
        // (a new issue hitting new_issue_users_hold users) may raise the verdict. Thin data can't
        // prove a release healthy either, so it stays HOLD (waiting for data) otherwise.
        val counted = if (waitingForData) findings.filter { it.countBased } else findings
        val worst = counted.maxOfOrNull { it.verdict } ?: Verdict.GO
        val verdict = if (waitingForData && worst == Verdict.GO) Verdict.HOLD else worst
        val reasons = counted.sortedByDescending { it.verdict.severity }.map { it.text }.ifEmpty {
            if (waitingForData) listOf("Only ${users ?: 0} users on this version so far; need ${t.minUsers} to judge it")
            else listOf("Crash numbers are inside every threshold")
        }
        return Result(
            verdict = verdict,
            reasons = reasons,
            nextAction = nextAction(platform, verdict, waitingForData && worst == Verdict.GO, rolloutPercent),
            waitingForData = waitingForData && worst == Verdict.GO,
            newOrRegressed = newOrRegressed,
        )
    }

    private fun isFirstSeenIn(issue: IssueSummary, version: String?): Boolean =
        version != null && issue.firstSeenVersion == version

    private fun nextAction(platform: Platform, verdict: Verdict, waiting: Boolean, rollout: Double?): String = when {
        waiting -> "Keep the rollout where it is until more users have this version."
        verdict == Verdict.HALT && platform == Platform.ANDROID ->
            "Halt the Play rollout: call halt_rollout with confirm=true, or Play Console > Release > Halt rollout."
        verdict == Verdict.HALT && platform == Platform.IOS ->
            "Pause the phased release: call pause_phased_release with confirm=true, or App Store Connect > the version > Pause Phased Release. If the release is already at 100%, ship a fix."
        verdict == Verdict.HOLD -> "Don't increase the rollout. Look at the issues listed and check again after the next run."
        rollout != null && rollout < 100.0 -> "Healthy. Safe to raise the rollout when you're ready."
        else -> "Healthy. Nothing to do."
    }

    private data class Finding(val verdict: Verdict, val text: String, val countBased: Boolean = false)

    private fun pct(v: Double) = String.format(Locale.ROOT, "%.2f%%", v)
    private fun pp(v: Double) = String.format(Locale.ROOT, "%.2f pp", v)
}
