package io.github.diasjakupov.releasewatch.crashlytics

import io.github.diasjakupov.releasewatch.google.AccessTokenProvider
import io.github.diasjakupov.releasewatch.google.ensureOk
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * Firebase Crashlytics REST API, v1alpha.
 *
 * Shapes follow Google's discovery document for firebasecrashlytics v1alpha (fetched Dec 18, 2026).
 * The report names "topVersions" and "topIssues" are not listed in that document: they come back
 * from the reports list call, which the startup key check runs so a wrong name shows up early.
 * NOT YET RUN AGAINST THE REAL API.
 */
class CrashlyticsApi(
    private val http: HttpClient,
    private val tokens: AccessTokenProvider,
    private val baseUrl: String = "https://firebasecrashlytics.googleapis.com/v1alpha",
) {
    suspend fun listReports(project: String, appId: String): ListReportsResponse =
        http.get("$baseUrl/projects/$project/apps/$appId/reports") {
            bearerAuth(tokens.token())
        }.ensureOk(SERVICE).body()

    suspend fun getReport(
        project: String,
        appId: String,
        report: String,
        start: Instant,
        end: Instant,
        errorTypes: List<String> = emptyList(),
        versionDisplayNames: List<String> = emptyList(),
        issueStates: List<String> = emptyList(),
        pageSize: Int = 25,
    ): Report = http.get("$baseUrl/projects/$project/apps/$appId/reports/$report") {
        bearerAuth(tokens.token())
        parameter("filter.interval.startTime", start.toString())
        parameter("filter.interval.endTime", end.toString())
        parameter("pageSize", pageSize)
        errorTypes.forEach { parameter("filter.issue.errorTypes", it) }
        versionDisplayNames.forEach { parameter("filter.version.displayNames", it) }
        issueStates.forEach { parameter("filter.issue.states", it) }
    }.ensureOk(SERVICE).body()

    suspend fun getIssue(project: String, appId: String, issueId: String): Issue =
        http.get("$baseUrl/projects/$project/apps/$appId/issues/$issueId") {
            bearerAuth(tokens.token())
        }.ensureOk(SERVICE).body()

    /** Reads only the parts of an event needed for a stack summary. No user, device or custom keys. */
    suspend fun getEventStack(project: String, appId: String, eventName: String): Event? {
        // The parent has to name the project the same way the event does (number or id), so take it from the event.
        val parent = eventName.substringBefore("/events/", missingDelimiterValue = "")
            .takeIf { it.startsWith("projects/") } ?: "projects/$project/apps/$appId"
        return http.get("$baseUrl/$parent/events:batchGet") {
            bearerAuth(tokens.token())
            parameter("names", eventName)
            parameter("readMask", "exceptions,threads,blameFrame,version")
        }.ensureOk(SERVICE).body<BatchGetEventsResponse>().events.firstOrNull()
    }

    companion object {
        const val SERVICE = "Crashlytics"
        const val REPORT_TOP_VERSIONS = "topVersions"
        const val REPORT_TOP_ISSUES = "topIssues"
    }
}

@Serializable
data class ListReportsResponse(val reports: List<Report> = emptyList())

@Serializable
data class Report(
    val name: String? = null,
    val displayName: String? = null,
    val groups: List<ReportGroup> = emptyList(),
)

@Serializable
data class ReportGroup(
    val version: Version? = null,
    val issue: Issue? = null,
    val metrics: List<IntervalMetrics> = emptyList(),
)

@Serializable
data class Version(
    val displayVersion: String? = null,
    val displayName: String? = null,
    val buildVersion: String? = null,
)

/** int64 values come as strings in Google's JSON. */
@Serializable
data class IntervalMetrics(
    val crashFreeUsersPercentage: Double? = null,
    val crashFreeSessionsPercentage: Double? = null,
    val eventsCount: String? = null,
    val impactedUsersCount: String? = null,
    val totalUsersCount: String? = null,
    val impactedSessionsCount: String? = null,
    val totalSessionsCount: String? = null,
)

@Serializable
data class Issue(
    val id: String? = null,
    val name: String? = null,
    val title: String? = null,
    val subtitle: String? = null,
    val errorType: String? = null,
    val state: String? = null,
    val firstSeenVersion: String? = null,
    val lastSeenVersion: String? = null,
    val firstSeenTime: String? = null,
    val lastSeenTime: String? = null,
    val sampleEvent: String? = null,
    val uri: String? = null,
    val signals: List<IssueSignal> = emptyList(),
)

@Serializable
data class IssueSignal(val signal: String? = null, val description: String? = null)

@Serializable
data class BatchGetEventsResponse(val events: List<Event> = emptyList())

@Serializable
data class Event(
    val exceptions: List<ExceptionInfo> = emptyList(),
    val threads: List<ThreadInfo> = emptyList(),
    val blameFrame: Frame? = null,
)

@Serializable
data class ExceptionInfo(
    val type: String? = null,
    val exceptionMessage: String? = null,
    val title: String? = null,
    val blamed: Boolean? = null,
    val frames: List<Frame> = emptyList(),
)

@Serializable
data class ThreadInfo(
    val name: String? = null,
    val crashed: Boolean? = null,
    val blamed: Boolean? = null,
    val frames: List<Frame> = emptyList(),
)

@Serializable
data class Frame(
    val symbol: String? = null,
    val file: String? = null,
    val line: String? = null,
    val library: String? = null,
    val blamed: Boolean? = null,
)
