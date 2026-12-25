package io.github.diasjakupov.releasewatch.release

import io.github.diasjakupov.releasewatch.appstore.AppStoreConnectApi
import io.github.diasjakupov.releasewatch.appstore.AppStoreVersionInfo
import io.github.diasjakupov.releasewatch.config.AppConfig
import io.github.diasjakupov.releasewatch.config.Config
import io.github.diasjakupov.releasewatch.config.SignalConfig
import io.github.diasjakupov.releasewatch.crashlytics.CrashlyticsSource
import io.github.diasjakupov.releasewatch.domain.CrashReading
import io.github.diasjakupov.releasewatch.domain.HealthInput
import io.github.diasjakupov.releasewatch.domain.HealthReport
import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.domain.PlayVitals
import io.github.diasjakupov.releasewatch.domain.ReleaseStatus
import io.github.diasjakupov.releasewatch.domain.SignalReading
import io.github.diasjakupov.releasewatch.domain.SignalScope
import io.github.diasjakupov.releasewatch.domain.Versions
import io.github.diasjakupov.releasewatch.google.ApiJson
import io.github.diasjakupov.releasewatch.health.HealthEvaluator
import io.github.diasjakupov.releasewatch.play.PlayPublisherApi
import io.github.diasjakupov.releasewatch.play.PlayVitalsSource
import io.github.diasjakupov.releasewatch.play.Track
import io.github.diasjakupov.releasewatch.play.TrackRelease
import io.github.diasjakupov.releasewatch.sources.CannotAskException
import io.github.diasjakupov.releasewatch.sources.CrashSource
import io.github.diasjakupov.releasewatch.sources.ReleaseRef
import io.github.diasjakupov.releasewatch.sources.SignalSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.time.Clock
import java.time.Duration
import java.util.Collections

/** A source the config doesn't set up, e.g. no App Store Connect key. */
class NotConfiguredException(message: String) : RuntimeException(message)

/**
 * Reads release status and health for one app and platform. Each source is optional:
 * a missing key leaves that part out and says so in the report's gaps.
 */
class ReleaseService(
    private val config: Config,
    private val crashlytics: CrashlyticsSource?,
    private val playVitals: PlayVitalsSource?,
    private val playPublisher: PlayPublisherApi?,
    private val appStore: AppStoreConnectApi?,
    private val clock: Clock = Clock.systemUTC(),
    private val sentry: CrashSource? = null,
    /** By type and connection name, e.g. "grafana.main". */
    private val signalSources: Map<String, SignalSource> = emptyMap(),
) {
    private val evaluator = HealthEvaluator(config.thresholds)
    private val window = Duration.ofHours(config.watch.windowHours.toLong())

    fun app(id: String): AppConfig = config.apps.firstOrNull { it.id == id }
        ?: throw IllegalArgumentException("Unknown app '$id'. Known apps: ${config.apps.joinToString { it.id }}")

    fun platforms(app: AppConfig): List<Platform> = listOfNotNull(
        Platform.ANDROID.takeIf { app.android != null },
        Platform.IOS.takeIf { app.ios != null },
    )

    suspend fun status(appId: String, platform: Platform): ReleaseStatus {
        val app = app(appId)
        return when (platform) {
            Platform.ANDROID -> androidStatus(app)
            Platform.IOS -> iosStatus(app)
        }
    }

    private suspend fun androidStatus(app: AppConfig): ReleaseStatus {
        val android = app.android ?: throw NotConfiguredException("${app.id} has no android section in the config")
        val api = playPublisher ?: throw NotConfiguredException("No Play service account configured (credentials.play_service_account)")
        val track = api.withEdit(android.packageName) { editId ->
            val json = api.getTrackJson(android.packageName, editId, android.track)
            PlayPublisherApi.EditOutcome(ApiJson.decodeFromJsonElement(Track.serializer(), json), committed = false)
        }
        return androidStatusFrom(app.id, android.track, track)
    }

    private suspend fun iosStatus(app: AppConfig): ReleaseStatus {
        val ios = app.ios ?: throw NotConfiguredException("${app.id} has no ios section in the config")
        val api = appStore ?: throw NotConfiguredException("No App Store Connect key configured (credentials.app_store_connect)")
        return iosStatusFrom(app.id, api.versions(ios.appStoreId))
    }

    suspend fun health(appId: String, platform: Platform, version: String? = null): HealthReport {
        val app = app(appId)
        val run = Run()

        val status = run.read("store status") { status(appId, platform) }
        val isBuild = version != null && platform == Platform.ANDROID && version.all(Char::isDigit)
        val wantedVersion = if (version == null) status?.version else version.takeUnless { isBuild }
        val wantedBuild = if (version == null) status?.build else version.takeIf { isBuild }

        // A Play release name is free text, often "412 (3.2.0)". Other tools know the plain version name.
        val plainVersion = if (platform == Platform.ANDROID) Versions.fromPlayReleaseName(wantedVersion) else wantedVersion

        val crash = readCrash(app, platform, wantedVersion, plainVersion, wantedBuild, run)
        val main = crash.firstOrNull { it.current != null }
        val current = main?.current
        val previous = main?.previous

        val packageName = if (platform == Platform.ANDROID) app.android?.packageName else app.ios?.bundleId
        val release = ReleaseRef(platform, current?.displayVersion ?: plainVersion, wantedBuild ?: current?.buildVersion, packageName)
        val before = previous?.let { ReleaseRef(platform, it.displayVersion, it.buildVersion, packageName) }
            ?: status?.takeIf { version == null }?.previousRelease(packageName)

        val (vitals, signals) = coroutineScope {
            val vitals = async { readVitals(app, platform, release.build, run) }
            val signals = async { readSignals(app, platform, release, before, run) }
            vitals.await() to signals.await()
        }

        val rules = app.signals.associateBy { it.name }
        val input = HealthInput(crash, vitals, signals, crashExpected = crashExpected(app, platform))
        val result = evaluator.evaluate(platform, input, status?.rolloutPercent, rules, run.silent.distinct())
        return HealthReport(
            app = app.id,
            platform = platform,
            version = current?.displayVersion ?: wantedVersion ?: status?.version,
            verdict = result.verdict,
            reasons = result.reasons,
            nextAction = result.nextAction,
            waitingForData = result.waitingForData,
            current = current,
            previous = previous,
            newOrRegressedIssues = result.newOrRegressed,
            topIssues = main?.issues.orEmpty().take(5),
            vitals = vitals,
            otherCrashSources = crash.filter { it !== main && it.current != null },
            signals = result.signals,
            raisedBy = result.raisedBy,
            unread = (run.unread + result.signals.filter { it.verdict == null && rules[it.name]?.hasLines == true }.map { it.key }).distinct(),
            status = status,
            gaps = run.gaps.toList(),
            sourceErrors = run.errors.toList(),
            checkedAt = clock.instant().toString(),
        )
    }

    /** With no crash tool and no Play vitals for this platform, the verdict rests on the signals alone. */
    private fun crashExpected(app: AppConfig, platform: Platform): Boolean {
        val firebase = if (platform == Platform.ANDROID) app.android?.firebaseAppId else app.ios?.firebaseAppId
        val sentryProject = if (platform == Platform.ANDROID) app.android?.sentryProject else app.ios?.sentryProject
        val vitals = platform == Platform.ANDROID && config.credentials.playServiceAccount != null
        return firebase != null || sentryProject != null || vitals || signalsFor(app, platform).isEmpty()
    }

    private suspend fun readCrash(
        app: AppConfig, platform: Platform, version: String?, plainVersion: String?, build: String?, run: Run,
    ): List<CrashReading> {
        val usesFirebase = (if (platform == Platform.ANDROID) app.android?.firebaseAppId else app.ios?.firebaseAppId) != null
        val usesSentry = (if (platform == Platform.ANDROID) app.android?.sentryProject else app.ios?.sentryProject) != null
        val firebaseGap = if (!usesFirebase || crashlytics == null) {
            if (usesFirebase) "no Firebase service account configured" else "no firebase_app_id for ${platform.id}"
        } else {
            crashlytics.missing(app, platform)
        }

        return buildList {
            when {
                firebaseGap == null -> add(readCrashSource(crashlytics!!, app, platform, version, build, run))
                usesFirebase -> add(unusable("Crashlytics", firebaseGap, run))
                // Someone on Sentry doesn't need to be told on every check that Crashlytics is absent.
                !usesSentry -> run.gaps += "crashlytics: $firebaseGap"
            }
            if (usesSentry) {
                // With no version from the store, both tools must still look at the same release.
                val seen = firstOrNull()?.current
                add(
                    if (sentry == null) unusable("Sentry", "its token is missing or could not be read", run)
                    else readCrashSource(sentry, app, platform, plainVersion ?: seen?.displayVersion ?: version, build ?: seen?.buildVersion, run),
                )
            }
        }
    }

    private fun unusable(label: String, why: String, run: Run): CrashReading {
        run.gaps += "${label.lowercase()}: $why"
        run.failed(label)
        return CrashReading(label, null, null)
    }

    private suspend fun readCrashSource(
        source: CrashSource, app: AppConfig, platform: Platform, version: String?, build: String?, run: Run,
    ): CrashReading {
        val id = source.label.lowercase()
        val pair = run.read("$id versions") { source.versions(app, platform, window, version, build) }
        if (pair?.current == null) {
            run.failed(source.label)
            return CrashReading(source.label, null, null)
        }
        val issues = run.read("$id issues") { source.issues(app, platform, window, pair, build) }
        // Rates without issues can't confirm that a new crash is gone, nor issues without rates that users are fine.
        if (issues == null || pair.current.crashFreeUsers == null) run.failed(source.label)
        return CrashReading(source.label, pair.current, pair.previous, issues.orEmpty())
    }

    private suspend fun readVitals(app: AppConfig, platform: Platform, build: String?, run: Run): PlayVitals? {
        if (platform != Platform.ANDROID) return null
        val label = HealthEvaluator.PLAY_VITALS
        if (playVitals == null) {
            run.gaps += "play vitals: no Play service account configured"
            if (config.credentials.playServiceAccount != null) run.failed(label)
            return null
        }
        if (build == null) {
            run.gaps += "play vitals: version code unknown"
            run.failed(label)
            return null
        }
        val errorsBefore = run.errors.size
        val vitals = run.read("play vitals") { playVitals.vitals(app.android!!.packageName, build) }
        when {
            vitals == null && run.errors.size > errorsBefore -> run.failed(label)
            // Play has nothing for new builds and small apps, so an empty answer is normal and only blocks a recovery.
            vitals?.userPerceivedCrashRate == null || vitals.userPerceivedAnrRate == null -> run.unread += label
        }
        return vitals
    }

    private fun signalsFor(app: AppConfig, platform: Platform) =
        app.signals.filter { it.platforms.isEmpty() || platform.id in it.platforms }

    /** Connections are asked side by side, but each one gets one query at a time, to stay inside its rate limit. */
    private suspend fun readSignals(app: AppConfig, platform: Platform, release: ReleaseRef, before: ReleaseRef?, run: Run): List<SignalReading> =
        coroutineScope {
            signalsFor(app, platform).groupBy { config.sources.keyOf(it) }
                .map { (key, signals) -> async { signals.map { readSignal(signalSources[key], it, release, before, run) } } }
                .awaitAll().flatten()
        }

    private suspend fun readSignal(source: SignalSource?, signal: SignalConfig, release: ReleaseRef, before: ReleaseRef?, run: Run): SignalReading {
        val reading = SignalReading(signal.name, signal.sourceType, signal.scope, signal.unit, value = null)
        fun gap(why: String): SignalReading {
            run.gaps += "${reading.key}: $why"
            return reading.copy(note = why)
        }
        if (source == null) return gap("its key is missing or could not be read")

        val now = try {
            source.measure(signal, release, window)
        } catch (e: CancellationException) {
            throw e
        } catch (e: CannotAskException) {
            return gap(e.message!!)
        } catch (e: Exception) {
            val why = e.message ?: e::class.simpleName ?: "error"
            run.errors += "${reading.key}: $why"
            return gap(why)
        }
        val measured = reading.copy(value = now?.value, samples = now?.samples)
        if (signal.scope == SignalScope.APP) return if (now == null) gap("no data") else measured

        // The comparison is a bonus: failing to read the old version must not hide the new one's number.
        val old = before?.let { ref ->
            try {
                source.measure(signal, ref, window)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (signal.worseByHold != null || signal.worseByHalt != null) {
                    run.gaps += "${reading.key}: no comparison with ${ref.name()}, ${e.message ?: e::class.simpleName}"
                }
                null
            }
        }
        if (now == null) {
            return gap(
                when {
                    before == null -> "no data for ${release.name()}"
                    old != null -> "no data for ${release.name()} yet, though ${before.name()} has some"
                    else -> "no data for ${release.name()} or ${before.name()}; check how the query picks the version"
                },
            )
        }
        return measured.copy(previousVersion = before?.name(), previousValue = old?.value, previousSamples = old?.samples)
    }

    private fun ReleaseRef.name() = version ?: build?.let { "build $it" } ?: "this version"

    private fun ReleaseStatus.previousRelease(packageName: String?): ReleaseRef? {
        if (previousVersion == null && previousBuild == null) return null
        val name = if (platform == Platform.ANDROID) Versions.fromPlayReleaseName(previousVersion) else previousVersion
        return ReleaseRef(platform, name, previousBuild, packageName)
    }

    /** What went wrong or was left out during one check. Sources read side by side, so the lists are synchronized. */
    private class Run {
        val gaps: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val errors: MutableList<String> = Collections.synchronizedList(mutableListOf())

        /** Gave nothing to judge. If one of these raised the last HOLD or HALT, that still stands. */
        val unread: MutableList<String> = Collections.synchronizedList(mutableListOf())

        /** The part of [unread] that the verdict should mention. */
        val silent: MutableList<String> = Collections.synchronizedList(mutableListOf())

        fun failed(source: String) {
            unread += source
            silent += source
        }

        suspend fun <T> read(what: String, block: suspend () -> T): T? = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotConfiguredException) {
            gaps += "$what: ${e.message}"
            null
        } catch (e: Exception) {
            val line = "$what: ${e.message ?: e::class.simpleName}"
            gaps += line
            errors += line
            null
        }
    }

    suspend fun issue(appId: String, issueId: String, platform: Platform?): CrashlyticsSource.IssueDetail {
        val app = app(appId)
        val source = crashlytics ?: throw NotConfiguredException("No Firebase service account configured")
        val project = app.firebaseProject ?: throw NotConfiguredException("${app.id} has no firebase_project")
        val candidates = listOfNotNull(
            app.android?.firebaseAppId?.takeIf { platform == null || platform == Platform.ANDROID },
            app.ios?.firebaseAppId?.takeIf { platform == null || platform == Platform.IOS },
        )
        require(candidates.isNotEmpty()) { "${app.id} has no firebase_app_id for that platform" }
        var last: Exception? = null
        for (firebaseAppId in candidates) {
            try {
                return source.issueDetail(project, firebaseAppId, issueId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
            }
        }
        throw last!!
    }

    companion object {
        internal fun androidStatusFrom(appId: String, trackName: String, track: Track): ReleaseStatus {
            val live = pickLiveRelease(track.releases)
            val replaced = track.releases.filter { it !== live && it.status == "completed" }.maxByOrNull(::topCode)
            val others = track.releases.filter { it !== live }
                .map { r -> "${r.name ?: r.versionCodes.joinToString()} (${r.status})" }
            return ReleaseStatus(
                app = appId,
                platform = Platform.ANDROID,
                version = live?.name,
                build = live?.versionCodes?.maxByOrNull { it.toLongOrNull() ?: 0 },
                state = live?.status,
                track = trackName,
                rolloutPercent = live?.let { r ->
                    when (r.status) {
                        "completed" -> 100.0
                        "inProgress", "halted" -> r.userFraction?.let { it * 100.0 }
                        else -> 0.0
                    }
                },
                previousVersion = replaced?.name,
                previousBuild = replaced?.let(::topCode)?.takeIf { it > 0 }?.toString(),
                otherReleases = others,
            )
        }

        private fun topCode(r: TrackRelease): Long = r.versionCodes.maxOfOrNull { it.toLongOrNull() ?: 0 } ?: 0

        /** The release being rolled out (or halted) wins over the completed one it replaces. */
        internal fun pickLiveRelease(releases: List<TrackRelease>): TrackRelease? {
            return releases.filter { it.status == "inProgress" || it.status == "halted" }.maxByOrNull(::topCode)
                ?: releases.filter { it.status == "completed" }.maxByOrNull(::topCode)
        }

        internal fun iosStatusFrom(appId: String, versions: List<AppStoreVersionInfo>): ReleaseStatus {
            val live = versions.firstOrNull { it.isLive }
            val others = versions.filter { it !== live }.take(3).map { "${it.versionString} (${it.state})" }
            val percent = when (live?.phasedReleaseState) {
                null -> if (live != null) 100.0 else null
                "COMPLETE" -> 100.0
                "INACTIVE" -> 0.0
                else -> AppStoreConnectApi.phasedPercent(live.phasedReleaseDay)
            }
            return ReleaseStatus(
                app = appId,
                platform = Platform.IOS,
                version = live?.versionString,
                state = live?.state,
                rolloutPercent = percent,
                phasedReleaseState = live?.phasedReleaseState,
                phasedReleaseDay = live?.phasedReleaseDay,
                previousVersion = live?.let { cur ->
                    versions.mapNotNull { it.versionString }.filter { cur.versionString != null && Versions.compare(it, cur.versionString) < 0 }.maxWithOrNull(Versions::compare)
                },
                otherReleases = others,
            )
        }
    }
}
