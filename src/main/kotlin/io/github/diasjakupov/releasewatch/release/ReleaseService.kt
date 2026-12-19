package io.github.diasjakupov.releasewatch.release

import io.github.diasjakupov.releasewatch.appstore.AppStoreConnectApi
import io.github.diasjakupov.releasewatch.appstore.AppStoreVersionInfo
import io.github.diasjakupov.releasewatch.config.AppConfig
import io.github.diasjakupov.releasewatch.config.Config
import io.github.diasjakupov.releasewatch.crashlytics.CrashlyticsSource
import io.github.diasjakupov.releasewatch.domain.HealthInput
import io.github.diasjakupov.releasewatch.domain.HealthReport
import io.github.diasjakupov.releasewatch.domain.IssueSummary
import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.domain.PlayVitals
import io.github.diasjakupov.releasewatch.domain.ReleaseStatus
import io.github.diasjakupov.releasewatch.domain.VersionCrashStats
import io.github.diasjakupov.releasewatch.google.ApiJson
import io.github.diasjakupov.releasewatch.health.HealthEvaluator
import io.github.diasjakupov.releasewatch.play.PlayPublisherApi
import io.github.diasjakupov.releasewatch.play.PlayVitalsSource
import io.github.diasjakupov.releasewatch.play.Track
import io.github.diasjakupov.releasewatch.play.TrackRelease
import kotlinx.coroutines.CancellationException
import java.time.Clock
import java.time.Duration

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
        val gaps = mutableListOf<String>()
        val errors = mutableListOf<String>()
        suspend fun <T> tryRead(what: String, block: suspend () -> T): T? = attempt(gaps, errors, what, block)

        val status = tryRead("store status") { status(appId, platform) }
        val wantedVersion: String?
        val wantedBuild: String?
        if (version != null) {
            val isBuild = platform == Platform.ANDROID && version.all(Char::isDigit)
            wantedVersion = if (isBuild) null else version
            wantedBuild = if (isBuild) version else null
        } else {
            wantedVersion = status?.version
            wantedBuild = status?.build
        }

        val firebaseAppId = when (platform) {
            Platform.ANDROID -> app.android?.firebaseAppId
            Platform.IOS -> app.ios?.firebaseAppId
        }
        var current: VersionCrashStats? = null
        var previous: VersionCrashStats? = null
        var issues: List<IssueSummary> = emptyList()
        if (firebaseAppId == null || app.firebaseProject == null) {
            gaps += "crashlytics: no firebase_app_id for ${platform.id}"
        } else if (crashlytics == null) {
            gaps += "crashlytics: no Firebase service account configured"
        } else {
            val pair = tryRead("crashlytics versions") {
                crashlytics.versions(app.firebaseProject, firebaseAppId, window, platform, wantedVersion, wantedBuild)
            }
            current = pair?.current
            previous = pair?.previous
            if (current != null) {
                val names = pair!!.all.filter { it.displayVersion == current.displayVersion && (wantedBuild == null || it.buildVersion == wantedBuild) }
                    .map { it.displayName }.ifEmpty { listOf(current.displayName) }
                issues = tryRead("crashlytics issues") {
                    crashlytics.topIssues(app.firebaseProject, firebaseAppId, window, platform, names)
                }.orEmpty()
            }
        }

        var vitals: PlayVitals? = null
        if (platform == Platform.ANDROID) {
            val build = wantedBuild ?: current?.buildVersion
            when {
                playVitals == null -> gaps += "play vitals: no Play service account configured"
                build == null -> gaps += "play vitals: version code unknown"
                else -> vitals = tryRead("play vitals") { playVitals.vitals(app.android!!.packageName, build) }
            }
        }

        val input = HealthInput(current, previous, issues, vitals)
        val result = evaluator.evaluate(platform, input, status?.rolloutPercent)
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
            topIssues = issues.take(5),
            vitals = vitals,
            status = status,
            gaps = gaps,
            sourceErrors = errors,
            checkedAt = clock.instant().toString(),
        )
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

    private suspend fun <T> attempt(gaps: MutableList<String>, errors: MutableList<String>, what: String, block: suspend () -> T): T? = try {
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

    companion object {
        internal fun androidStatusFrom(appId: String, trackName: String, track: Track): ReleaseStatus {
            val live = pickLiveRelease(track.releases)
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
                otherReleases = others,
            )
        }

        /** The release being rolled out (or halted) wins over the completed one it replaces. */
        internal fun pickLiveRelease(releases: List<TrackRelease>): TrackRelease? {
            fun top(r: TrackRelease) = r.versionCodes.maxOfOrNull { it.toLongOrNull() ?: 0 } ?: 0
            return releases.filter { it.status == "inProgress" || it.status == "halted" }.maxByOrNull(::top)
                ?: releases.filter { it.status == "completed" }.maxByOrNull(::top)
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
                otherReleases = others,
            )
        }
    }
}
