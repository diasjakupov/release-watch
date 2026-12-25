package io.github.diasjakupov.releasewatch.sentry

import io.github.diasjakupov.releasewatch.config.AppConfig
import io.github.diasjakupov.releasewatch.config.SentryConnection
import io.github.diasjakupov.releasewatch.domain.IssueSummary
import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.domain.VersionCrashStats
import io.github.diasjakupov.releasewatch.domain.VersionPair
import io.github.diasjakupov.releasewatch.domain.Versions
import io.github.diasjakupov.releasewatch.google.ensureOk
import io.github.diasjakupov.releasewatch.google.guarded
import io.github.diasjakupov.releasewatch.sources.CrashSource
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.time.Duration

/**
 * Sentry release health: crash-free users and sessions per release, and unhandled issues first seen in it.
 * Shapes follow Sentry's API docs and source (read Dec 25, 2026). NOT YET RUN AGAINST THE REAL API.
 */
class SentrySource(private val http: HttpClient, private val connection: SentryConnection, private val token: String) : CrashSource {
    override val label = "Sentry"
    private val base = "${connection.url.trimEnd('/')}/api/0/organizations/${connection.org}"

    override fun missing(app: AppConfig, platform: Platform): String? =
        if (project(app, platform) == null) "no sentry_project for ${platform.id}" else null

    override suspend fun versions(app: AppConfig, platform: Platform, window: Duration, version: String?, build: String?): VersionPair {
        val appId = if (platform == Platform.ANDROID) app.android?.packageName else app.ios?.bundleId
        val releases = releases(project(app, platform)!!, window)
        val mine = releases.filter { r -> r.pkg == null || appId == null || r.pkg == appId }
        // A wrong package name would otherwise look like "no data yet" forever.
        check(mine.isNotEmpty() || releases.isEmpty()) {
            "none of the ${releases.size} releases belong to $appId, e.g. ${releases.first().name}"
        }
        return Versions.pair(mine.map { it.toStats() }, platform, version, build, exactBuild = true)
    }

    override suspend fun issues(app: AppConfig, platform: Platform, window: Duration, pair: VersionPair, build: String?): List<IssueSummary> {
        val current = pair.current ?: return emptyList()
        val names = pair.all.filter { it.displayVersion == current.displayVersion && (build == null || it.buildVersion == build) }
            .map { it.displayName }.ifEmpty { listOf(current.displayName) }
        val quoted = names.joinToString(",") { "\"${it.replace("\"", "")}\"" }
        val found: List<Issue> = guarded(label) {
            http.get("$base/issues/") {
                common(project(app, platform)!!, window)
                parameter("query", "error.unhandled:true firstRelease:" + if (names.size == 1) quoted else "[$quoted]")
                parameter("sort", "user")
                parameter("limit", "10")
            }.ensureOk(label).body()
        }
        return found.map { issue ->
            IssueSummary(
                id = issue.id,
                title = issue.title ?: "(no title)",
                subtitle = issue.culprit,
                // error.unhandled was in the query, so these are crashes whatever level they carry.
                errorType = "FATAL",
                impactedUsers = issue.userCount,
                events = issue.count?.toLongOrNull(),
                firstSeenVersion = current.displayVersion,
                url = issue.permalink,
            )
        }
    }

    /** For check-keys: proves the token and names what was found. */
    suspend fun probe(app: AppConfig, platform: Platform): String {
        val releases = releases(project(app, platform)!!, Duration.ofDays(1))
        return "read release health for project ${project(app, platform)}: " +
            if (releases.isEmpty()) "no sessions in the last 24 hours" else "${releases.size} release(s), e.g. ${releases.first().name}"
    }

    private fun project(app: AppConfig, platform: Platform) =
        if (platform == Platform.ANDROID) app.android?.sentryProject else app.ios?.sentryProject

    private suspend fun releases(project: String, window: Duration): List<Release> {
        val response: Sessions = guarded(label) {
            http.get("$base/sessions/") {
                common(project, window)
                // Sentry returns the top groups by the first field, so users come first.
                FIELDS.forEach { parameter("field", it) }
                parameter("groupBy", "release")
                parameter("interval", "${interval(window)}h")
                parameter("includeSeries", "0")
                parameter("per_page", "100")
            }.ensureOk(label).body()
        }
        return response.groups.mapNotNull { group -> group.by["release"]?.let { parse(it, group.totals) } }
    }

    private fun HttpRequestBuilder.common(project: String, window: Duration) {
        bearerAuth(token)
        parameter("project", project)
        parameter("statsPeriod", "${window.toHours()}h")
        connection.environment?.let { parameter("environment", it) }
    }

    @Serializable
    private data class Sessions(val groups: List<Group> = emptyList())

    @Serializable
    private data class Group(val by: Map<String, String?> = emptyMap(), val totals: Map<String, JsonPrimitive> = emptyMap())

    @Serializable
    private data class Issue(
        val id: String,
        val title: String? = null,
        val culprit: String? = null,
        val permalink: String? = null,
        val count: String? = null,
        val userCount: Long? = null,
    )

    internal data class Release(
        val name: String,
        val pkg: String?,
        val version: String,
        val build: String?,
        val crashFreeUsers: Double?,
        val crashFreeSessions: Double?,
        val users: Long?,
    ) {
        fun toStats() = VersionCrashStats(name, version, build, crashFreeUsers, crashFreeSessions, users, null)
    }

    companion object {
        private val FIELDS = listOf("count_unique(user)", "crash_free_rate(user)", "crash_free_rate(session)")

        // The mobile SDKs name releases package@version+build, e.g. com.example.app@3.2.0+412.
        private val NAME = Regex("""^(?:(.+)@)?([^@+]+)(?:\+(.+))?$""")

        /** Sentry allows 10,000 points per answer, so 100 releases get at most 90 steps. Steps must divide a day. */
        internal fun interval(window: Duration): Int = listOf(1, 2, 3, 4, 6, 8, 12, 24).firstOrNull { window.toHours() / it <= 90 } ?: 24

        /** Rates arrive as fractions: Sentry computes them as 1 minus the crash rate. */
        internal fun parse(name: String, totals: Map<String, JsonPrimitive>): Release? {
            val (pkg, version, build) = NAME.find(name)?.destructured ?: return null
            return Release(
                name = name,
                pkg = pkg.ifEmpty { null },
                version = version,
                build = build.ifEmpty { null },
                crashFreeUsers = totals["crash_free_rate(user)"]?.doubleOrNull?.let { it * 100 },
                crashFreeSessions = totals["crash_free_rate(session)"]?.doubleOrNull?.let { it * 100 },
                users = totals["count_unique(user)"]?.doubleOrNull?.toLong(),
            )
        }
    }
}
