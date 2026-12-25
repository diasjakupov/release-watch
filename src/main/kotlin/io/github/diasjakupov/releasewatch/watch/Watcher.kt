package io.github.diasjakupov.releasewatch.watch

import io.github.diasjakupov.releasewatch.alerts.AlertMessage
import io.github.diasjakupov.releasewatch.alerts.Notifier
import io.github.diasjakupov.releasewatch.config.Config
import io.github.diasjakupov.releasewatch.domain.HealthReport
import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.domain.Verdict
import io.github.diasjakupov.releasewatch.google.ApiJson
import io.github.diasjakupov.releasewatch.health.HealthEvaluator
import io.github.diasjakupov.releasewatch.release.ReleaseService
import io.github.diasjakupov.releasewatch.store.Store
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlin.time.Duration.Companion.minutes

/**
 * Decides whether a new check result is worth a message.
 * "Waiting for data" counts as GO, so a fresh release with few users never pages anyone.
 */
object AlertPolicy {
    enum class Decision { NONE, ALERT, RECOVERY }

    fun effective(verdict: Verdict, waitingForData: Boolean): Verdict =
        if (waitingForData) Verdict.GO else verdict

    /**
     * What identifies "the same release" between checks. On Android the version code: the Play
     * release name is free text and Crashlytics may or may not know the build, so a label can
     * change while the build stays the same. On iOS the version string.
     */
    fun versionKey(report: HealthReport): String? = when (report.platform) {
        Platform.ANDROID -> (report.status?.build ?: report.current?.buildVersion)?.let { "build $it" } ?: report.version
        Platform.IOS -> report.version
    }

    /**
     * @param recentWorst the worst effective verdict this same version had within the HOLD repeat
     *   window, or null. A HOLD that only returns after a short GO is not announced again.
     */
    fun decide(previous: Store.Snapshot?, current: HealthReport, notifyRecovery: Boolean, recentWorst: Verdict? = null): Decision {
        val now = effective(current.verdict, current.waitingForData)
        val sameVersion = previous != null && previous.version == versionKey(current)
        val before = if (sameVersion) effective(previous!!.verdict, previous.waitingForData) else Verdict.GO
        val suppressRepeatHold = now == Verdict.HOLD && recentWorst != null && recentWorst.severity >= Verdict.HOLD.severity
        return when {
            now.severity > before.severity && !suppressRepeatHold -> Decision.ALERT
            now == Verdict.GO && before != Verdict.GO -> if (notifyRecovery) Decision.RECOVERY else Decision.NONE
            else -> Decision.NONE
        }
    }
}

/**
 * Silence is not a recovery. When a source that raised HOLD or HALT for this version gives nothing to judge
 * now, what it said last still stands until it answers again or the version changes.
 */
object CarryOver {
    fun apply(previous: Store.Snapshot?, report: HealthReport): HealthReport {
        if (previous == null || previous.version != AlertPolicy.versionKey(report)) return report
        val before = runCatching { ApiJson.decodeFromString(HealthReport.serializer(), previous.reportJson).raisedBy }.getOrDefault(emptyMap())
        val standing = before.filterKeys { it in report.unread && it !in report.raisedBy }
        val worst = standing.values.maxByOrNull { it.severity } ?: return report

        val said = standing.map { (source, verdict) -> "$source said $verdict earlier and has nothing to judge now, so that stands" }
        val merged = report.copy(raisedBy = report.raisedBy + standing)
        val now = AlertPolicy.effective(report.verdict, report.waitingForData)
        if (worst.severity <= now.severity) return merged.copy(reasons = report.reasons + said)
        return merged.copy(
            verdict = worst,
            waitingForData = false,
            reasons = said + report.reasons,
            nextAction = HealthEvaluator.nextAction(report.platform, worst),
        )
    }
}

/** Runs one check of every app and platform, stores it, and sends alerts. */
class Watcher(
    private val config: Config,
    private val service: ReleaseService,
    private val store: Store,
    private val notifiers: List<Notifier>,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(Watcher::class.java)
    private val lock = Mutex()

    data class CheckOutcome(
        val app: String,
        val platform: Platform,
        val verdict: Verdict?,
        val waitingForData: Boolean,
        val alerted: Boolean,
        val error: String?,
        val report: HealthReport? = null,
    )

    /** Checks everything once. Overlapping calls wait for the running one instead of doubling up. */
    suspend fun checkAll(): List<CheckOutcome> = lock.withLock {
        config.apps.flatMap { app -> service.platforms(app).map { checkOne(app.id, app.name, it) } }
    }

    private suspend fun checkOne(appId: String, appName: String, platform: Platform): CheckOutcome {
        val report = try {
            service.health(appId, platform)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return failed(appId, platform, "check failed: ${e.message}")
        }
        return try {
            record(appId, appName, platform, report)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed(appId, platform, "could not record the check: ${e.message}")
        }
    }

    private suspend fun failed(appId: String, platform: Platform, message: String): CheckOutcome {
        runCatching { store.log(appId, platform, Store.LogKind.ERROR, message) }
        log.warn("{} {}: {}", appId, platform.id, message)
        return CheckOutcome(appId, platform, null, false, false, message)
    }

    private suspend fun record(appId: String, appName: String, platform: Platform, fresh: HealthReport): CheckOutcome {
        // Every data source failed this run: a "no data" HOLD here would read as a recovery from an
        // earlier HALT and then alert again next hour. Keep the last real verdict instead.
        val judgedAnything = fresh.current != null || fresh.vitals != null || fresh.signals.any { it.verdict != null }
        if (!judgedAnything && fresh.sourceErrors.isNotEmpty()) {
            return failed(appId, platform, "no crash data this run, verdict not recorded: ${fresh.sourceErrors.joinToString("; ")}")
        }

        val key = AlertPolicy.versionKey(fresh)
        if (key == null && fresh.sourceErrors.isNotEmpty()) {
            return failed(appId, platform, "could not tell which version is live, verdict not recorded: ${fresh.sourceErrors.joinToString("; ")}")
        }
        val now = Instant.now(clock)
        val previous = store.latestSnapshot(appId, platform)
        val report = CarryOver.apply(previous, fresh)
        val repeatHours = config.alerts.holdRepeatHours
        val recentWorst = if (repeatHours > 0) store.worstVerdictSince(appId, platform, key, now.minus(Duration.ofHours(repeatHours.toLong()))) else null
        val decision = AlertPolicy.decide(previous, report, config.alerts.notifyRecovery, recentWorst)

        var alerted = false
        var undelivered = false
        if (decision != AlertPolicy.Decision.NONE && notifiers.isNotEmpty()) {
            val prevVerdict = previous?.takeIf { it.version == key }
                ?.let { AlertPolicy.effective(it.verdict, it.waitingForData) }
            val message = AlertMessage.from(report, prevVerdict, appName)
            for (n in notifiers) {
                try {
                    n.send(message)
                    alerted = true
                    store.log(appId, platform, Store.LogKind.ALERT, "sent to ${n.name}: ${message.title}")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    store.log(appId, platform, Store.LogKind.ALERT_FAILED, "${n.name}: ${e.message}")
                    log.warn("Alert to {} failed: {}", n.name, e.message)
                }
            }
            undelivered = !alerted
        }

        // When no channel took the alert, leave the snapshot out so the next run sees the same
        // change and tries again, instead of treating it as already announced.
        if (!undelivered) {
            store.saveSnapshot(
                Store.Snapshot(
                    app = appId,
                    platform = platform,
                    version = key,
                    takenAt = now,
                    verdict = report.verdict,
                    waitingForData = report.waitingForData,
                    reportJson = ApiJson.encodeToString(HealthReport.serializer(), report),
                ),
            )
        }
        val summary = buildString {
            append("${report.verdict}")
            if (report.waitingForData) append(" (waiting for data)")
            append(" ${report.version ?: "unknown version"}")
            if (report.gaps.isNotEmpty()) append("; gaps: ${report.gaps.joinToString("; ")}")
            if (undelivered) append("; alert not delivered, will retry next check")
        }
        store.log(appId, platform, Store.LogKind.CHECK, summary)
        return CheckOutcome(appId, platform, report.verdict, report.waitingForData, alerted, null, report)
    }

    /** Checks now, then every interval, until the scope is cancelled. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        val interval = config.watch.intervalMinutes.minutes
        while (isActive) {
            try {
                val outcomes = checkAll()
                log.info("Checked {} release(s): {}", outcomes.size,
                    outcomes.joinToString { "${it.app}/${it.platform.id}=${it.verdict ?: "error"}" })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("Scheduled check failed: {}", e.message)
            }
            delay(interval)
        }
    }
}
