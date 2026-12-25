package io.github.diasjakupov.releasewatch.crashlytics

import io.github.diasjakupov.releasewatch.config.AppConfig
import io.github.diasjakupov.releasewatch.domain.IssueSummary
import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.domain.VersionCrashStats
import io.github.diasjakupov.releasewatch.domain.VersionPair
import io.github.diasjakupov.releasewatch.domain.Versions
import io.github.diasjakupov.releasewatch.sources.CrashSource
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

/** Turns Crashlytics reports into the numbers the health rules need. */
class CrashlyticsSource(private val api: CrashlyticsApi, private val clock: Clock = Clock.systemUTC()) : CrashSource {
    override val label = "Crashlytics"

    override fun missing(app: AppConfig, platform: Platform): String? =
        if (app.firebaseProject == null || firebaseAppId(app, platform) == null) "no firebase_app_id for ${platform.id}" else null

    override suspend fun versions(app: AppConfig, platform: Platform, window: Duration, version: String?, build: String?): VersionPair =
        versions(app.firebaseProject!!, firebaseAppId(app, platform)!!, window, platform, version, build)

    override suspend fun issues(app: AppConfig, platform: Platform, window: Duration, pair: VersionPair, build: String?): List<IssueSummary> {
        val current = pair.current ?: return emptyList()
        val names = pair.all.filter { it.displayVersion == current.displayVersion && (build == null || it.buildVersion == build) }
            .map { it.displayName }.ifEmpty { listOf(current.displayName) }
        return topIssues(app.firebaseProject!!, firebaseAppId(app, platform)!!, window, platform, names)
    }

    private fun firebaseAppId(app: AppConfig, platform: Platform) =
        if (platform == Platform.ANDROID) app.android?.firebaseAppId else app.ios?.firebaseAppId

    /**
     * Crash-free numbers per version over the window, for fatal crashes only.
     * Android matches on version code (build), iOS on the display version, which can span several builds.
     */
    suspend fun versions(project: String, appId: String, window: Duration, platform: Platform, version: String?, build: String?): VersionPair {
        val (start, end) = interval(window)
        val report = api.getReport(
            project, appId, CrashlyticsApi.REPORT_TOP_VERSIONS, start, end,
            errorTypes = fatalTypes(platform), pageSize = 50,
        )
        val all = report.groups.mapNotNull { it.toStats() }
        return Versions.pair(all, platform, version, build)
    }

    suspend fun topIssues(project: String, appId: String, window: Duration, platform: Platform, displayNames: List<String>, limit: Int = 10): List<IssueSummary> {
        if (displayNames.isEmpty()) return emptyList()
        val (start, end) = interval(window)
        val report = api.getReport(
            project, appId, CrashlyticsApi.REPORT_TOP_ISSUES, start, end,
            errorTypes = fatalTypes(platform), versionDisplayNames = displayNames,
            issueStates = listOf("OPEN", "CLOSED", "MUTED"), pageSize = limit,
        )
        return report.groups.mapNotNull { group ->
            val issue = group.issue ?: return@mapNotNull null
            val m = group.metrics.firstOrNull()
            issue.toSummary(impactedUsers = m?.impactedUsersCount?.toLongOrNull(), events = m?.eventsCount?.toLongOrNull())
        }.sortedByDescending { it.impactedUsers ?: 0 }
    }

    suspend fun issueDetail(project: String, appId: String, issueId: String): IssueDetail {
        val issue = api.getIssue(project, appId, issueId)
        val stack = issue.sampleEvent?.let { runCatching { api.getEventStack(project, appId, it) }.getOrNull() }
        return IssueDetail(
            summary = issue.toSummary(null, null),
            state = issue.state,
            lastSeenVersion = issue.lastSeenVersion,
            firstSeenTime = issue.firstSeenTime,
            lastSeenTime = issue.lastSeenTime,
            stack = stack?.let(::stackSummary).orEmpty(),
        )
    }

    data class IssueDetail(
        val summary: IssueSummary,
        val state: String?,
        val lastSeenVersion: String?,
        val firstSeenTime: String?,
        val lastSeenTime: String?,
        val stack: List<String>,
    )

    private fun interval(window: Duration): Pair<Instant, Instant> {
        val end = clock.instant().truncatedTo(ChronoUnit.HOURS)
        return end.minus(window) to end
    }

    // ANRs come from Play vitals on Android, so Crashlytics is asked for fatal crashes only.
    private fun fatalTypes(platform: Platform) = listOf("FATAL")

    companion object {
        internal fun ReportGroup.toStats(): VersionCrashStats? {
            val v = version ?: return null
            val m = metrics.firstOrNull()
            return VersionCrashStats(
                displayName = v.displayName ?: listOfNotNull(v.displayVersion, v.buildVersion?.let { "($it)" }).joinToString(" "),
                displayVersion = v.displayVersion ?: v.displayName.orEmpty(),
                buildVersion = v.buildVersion,
                crashFreeUsers = m?.crashFreeUsersPercentage,
                crashFreeSessions = m?.crashFreeSessionsPercentage,
                totalUsers = m?.totalUsersCount?.toLongOrNull(),
                impactedUsers = m?.impactedUsersCount?.toLongOrNull(),
            )
        }

        internal fun Issue.toSummary(impactedUsers: Long?, events: Long?) = IssueSummary(
            id = id ?: name?.substringAfterLast('/') ?: "unknown",
            title = title ?: "(no title)",
            subtitle = subtitle,
            errorType = errorType,
            impactedUsers = impactedUsers,
            events = events,
            firstSeenVersion = firstSeenVersion,
            signals = signals.mapNotNull { it.signal },
            url = uri,
        )

        internal fun stackSummary(event: Event, maxFrames: Int = 8): List<String> {
            val exception = event.exceptions.firstOrNull { it.blamed == true } ?: event.exceptions.firstOrNull()
            val frames = exception?.frames?.takeIf { it.isNotEmpty() }
                ?: (event.threads.firstOrNull { it.blamed == true || it.crashed == true } ?: event.threads.firstOrNull())?.frames
                ?: emptyList()
            val header = exception?.let { listOfNotNull(it.type ?: it.title, it.exceptionMessage).joinToString(": ") }
            return buildList {
                header?.takeIf { it.isNotBlank() }?.let(::add)
                frames.take(maxFrames).forEach { f ->
                    val where = listOfNotNull(f.file, f.line).joinToString(":")
                    val mark = if (f.blamed == true) "  <- blamed" else ""
                    add("  at ${f.symbol ?: f.library ?: "?"}${if (where.isNotEmpty()) " ($where)" else ""}$mark")
                }
            }
        }
    }
}
