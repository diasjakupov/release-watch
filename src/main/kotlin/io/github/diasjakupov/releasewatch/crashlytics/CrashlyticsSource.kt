package io.github.diasjakupov.releasewatch.crashlytics

import io.github.diasjakupov.releasewatch.domain.IssueSummary
import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.domain.VersionCrashStats
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

/** Turns Crashlytics reports into the numbers the health rules need. */
class CrashlyticsSource(private val api: CrashlyticsApi, private val clock: Clock = Clock.systemUTC()) {

    data class VersionPair(val current: VersionCrashStats?, val previous: VersionCrashStats?, val all: List<VersionCrashStats>)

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
        val current = pickCurrent(all, platform, version, build)
        val previous = current?.let { cur -> all.filter { isOlder(it, cur, platform) }.maxWithOrNull(versionOrder(platform)) }
        return VersionPair(current, previous, all)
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

        /**
         * For Android, a version code identifies one build. For iOS the same display version
         * may have several builds in Crashlytics, so all of them are merged into one line.
         */
        internal fun pickCurrent(all: List<VersionCrashStats>, platform: Platform, version: String?, build: String?): VersionCrashStats? {
            if (platform == Platform.ANDROID && build != null) {
                all.firstOrNull { it.buildVersion == build }?.let { return it }
            }
            if (version == null) return all.maxWithOrNull(versionOrder(platform))
            val matches = all.filter { it.displayVersion == version }
            return when (matches.size) {
                0 -> null
                1 -> matches.single()
                else -> merge(matches)
            }
        }

        /** Merges builds of one version, weighting crash-free rates by users. Users across builds may overlap, so totals are approximate. */
        internal fun merge(builds: List<VersionCrashStats>): VersionCrashStats {
            val users = builds.sumOf { it.totalUsers ?: 0 }
            fun weighted(f: (VersionCrashStats) -> Double?): Double? {
                val withData = builds.filter { f(it) != null && (it.totalUsers ?: 0) > 0 }
                if (withData.isEmpty()) return builds.firstNotNullOfOrNull(f)
                val w = withData.sumOf { it.totalUsers!! }.toDouble()
                return withData.sumOf { f(it)!! * it.totalUsers!! } / w
            }
            return VersionCrashStats(
                displayName = builds.joinToString(", ") { it.displayName },
                displayVersion = builds.first().displayVersion,
                buildVersion = null,
                crashFreeUsers = weighted { it.crashFreeUsers },
                crashFreeSessions = weighted { it.crashFreeSessions },
                totalUsers = users,
                impactedUsers = builds.sumOf { it.impactedUsers ?: 0 },
            )
        }

        internal fun versionOrder(platform: Platform): Comparator<VersionCrashStats> =
            if (platform == Platform.ANDROID) {
                compareBy<VersionCrashStats> { it.buildVersion?.toLongOrNull() ?: -1 }
                    .thenComparator { a, b -> compareVersions(a.displayVersion, b.displayVersion) }
            } else {
                Comparator { a, b -> compareVersions(a.displayVersion, b.displayVersion) }
            }

        private fun isOlder(candidate: VersionCrashStats, current: VersionCrashStats, platform: Platform): Boolean =
            if (platform == Platform.IOS || current.buildVersion == null) {
                compareVersions(candidate.displayVersion, current.displayVersion) < 0
            } else {
                versionOrder(platform).compare(candidate, current) < 0 && candidate.displayVersion != current.displayVersion
            }

        /** Compares "3.10.1" and "3.9" numerically, part by part. Non-numeric parts sort as text. */
        fun compareVersions(a: String, b: String): Int {
            val pa = a.split('.', '-', '+')
            val pb = b.split('.', '-', '+')
            for (i in 0 until maxOf(pa.size, pb.size)) {
                val x = pa.getOrNull(i) ?: "0"
                val y = pb.getOrNull(i) ?: "0"
                val nx = x.toLongOrNull()
                val ny = y.toLongOrNull()
                val c = if (nx != null && ny != null) nx.compareTo(ny) else x.compareTo(y)
                if (c != 0) return c
            }
            return 0
        }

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
