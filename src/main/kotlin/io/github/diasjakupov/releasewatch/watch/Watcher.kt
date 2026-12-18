package io.github.diasjakupov.releasewatch.watch

import io.github.diasjakupov.releasewatch.alerts.AlertMessage
import io.github.diasjakupov.releasewatch.alerts.Notifier
import io.github.diasjakupov.releasewatch.config.Config
import io.github.diasjakupov.releasewatch.domain.HealthReport
import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.domain.Verdict
import io.github.diasjakupov.releasewatch.google.ApiJson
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

    fun decide(previous: Store.Snapshot?, current: HealthReport, notifyRecovery: Boolean): Decision {
        val now = effective(current.verdict, current.waitingForData)
        val sameVersion = previous != null && previous.version == current.version
        val before = if (sameVersion) effective(previous!!.verdict, previous.waitingForData) else Verdict.GO
        return when {
            now.severity > before.severity -> Decision.ALERT
            now == Verdict.GO && before != Verdict.GO -> if (notifyRecovery) Decision.RECOVERY else Decision.NONE
            else -> Decision.NONE
        }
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

    data class CheckOutcome(val app: String, val platform: Platform, val verdict: Verdict?, val waitingForData: Boolean, val alerted: Boolean, val error: String?)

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
            store.log(appId, platform, Store.LogKind.ERROR, "check failed: ${e.message}")
            log.warn("Check failed for {} {}: {}", appId, platform.id, e.message)
            return CheckOutcome(appId, platform, null, false, false, e.message)
        }
        val previous = store.latestSnapshot(appId, platform)
        store.saveSnapshot(
            Store.Snapshot(
                app = appId,
                platform = platform,
                version = report.version,
                takenAt = Instant.now(clock),
                verdict = report.verdict,
                waitingForData = report.waitingForData,
                reportJson = ApiJson.encodeToString(HealthReport.serializer(), report),
            ),
        )
        val summary = buildString {
            append("${report.verdict}")
            if (report.waitingForData) append(" (waiting for data)")
            append(" ${report.version ?: "unknown version"}")
            if (report.gaps.isNotEmpty()) append("; gaps: ${report.gaps.joinToString("; ")}")
        }
        store.log(appId, platform, Store.LogKind.CHECK, summary)

        val decision = AlertPolicy.decide(previous, report, config.alerts.notifyRecovery)
        var alerted = false
        if (decision != AlertPolicy.Decision.NONE && notifiers.isNotEmpty()) {
            val prevVerdict = previous?.takeIf { it.version == report.version }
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
        }
        return CheckOutcome(appId, platform, report.verdict, report.waitingForData, alerted, null)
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
