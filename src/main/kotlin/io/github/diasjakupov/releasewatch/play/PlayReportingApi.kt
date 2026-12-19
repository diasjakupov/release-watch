package io.github.diasjakupov.releasewatch.play

import io.github.diasjakupov.releasewatch.domain.PlayVitals
import io.github.diasjakupov.releasewatch.google.AccessTokenProvider
import io.github.diasjakupov.releasewatch.google.ensureOk
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.serialization.Serializable
import java.time.LocalDate

/**
 * Google Play Developer Reporting API v1beta1: crash and ANR rate per version code.
 * Shapes follow Google's discovery document (fetched Dec 18, 2026). NOT YET RUN AGAINST THE REAL API.
 */
class PlayReportingApi(
    private val http: HttpClient,
    private val tokens: AccessTokenProvider,
    private val baseUrl: String = "https://playdeveloperreporting.googleapis.com/v1beta1",
) {
    suspend fun metricSet(packageName: String, set: MetricSetName): MetricSet =
        http.get("$baseUrl/apps/$packageName/${set.path}") { bearerAuth(tokens.token()) }
            .ensureOk(SERVICE).body()

    suspend fun query(packageName: String, set: MetricSetName, request: MetricSetQuery): MetricSetResponse =
        http.post("$baseUrl/apps/$packageName/${set.path}:query") {
            bearerAuth(tokens.token())
            contentType(ContentType.Application.Json)
            setBody(request)
        }.ensureOk(SERVICE).body()

    companion object {
        const val SERVICE = "Play Developer Reporting"
    }
}

enum class MetricSetName(val path: String, val rateMetric: String) {
    CRASH("crashRateMetricSet", "userPerceivedCrashRate"),
    ANR("anrRateMetricSet", "userPerceivedAnrRate"),
}

@Serializable
data class MetricSet(val name: String? = null, val freshnessInfo: FreshnessInfo? = null)

@Serializable
data class FreshnessInfo(val freshnesses: List<Freshness> = emptyList())

@Serializable
data class Freshness(val aggregationPeriod: String? = null, val latestEndTime: GoogleDateTime? = null)

@Serializable
data class GoogleDateTime(
    val year: Int? = null,
    val month: Int? = null,
    val day: Int? = null,
    val hours: Int? = null,
    val timeZone: TimeZoneId? = null,
)

@Serializable
data class TimeZoneId(val id: String? = null)

@Serializable
data class TimelineSpec(val aggregationPeriod: String, val startTime: GoogleDateTime, val endTime: GoogleDateTime)

@Serializable
data class MetricSetQuery(
    val timelineSpec: TimelineSpec,
    val dimensions: List<String>,
    val metrics: List<String>,
    val filter: String? = null,
    val pageSize: Int? = null,
)

@Serializable
data class MetricSetResponse(val rows: List<MetricsRow> = emptyList(), val nextPageToken: String? = null)

@Serializable
data class MetricsRow(
    val aggregationPeriod: String? = null,
    val startTime: GoogleDateTime? = null,
    val dimensions: List<DimensionValue> = emptyList(),
    val metrics: List<MetricValue> = emptyList(),
)

@Serializable
data class DimensionValue(val dimension: String? = null, val stringValue: String? = null, val int64Value: String? = null)

@Serializable
data class MetricValue(val metric: String? = null, val decimalValue: DecimalValue? = null)

@Serializable
data class DecimalValue(val value: String? = null)

/** Reads daily vitals for one version code and folds them into one number per metric. */
class PlayVitalsSource(private val api: PlayReportingApi) {

    suspend fun vitals(packageName: String, versionCode: String, days: Int = 3): PlayVitals {
        val crash = daily(packageName, MetricSetName.CRASH, versionCode, days)
        val anr = daily(packageName, MetricSetName.ANR, versionCode, days)
        return PlayVitals(
            versionCode = versionCode,
            userPerceivedCrashRate = crash.rate,
            userPerceivedAnrRate = anr.rate,
            distinctUsers = maxOf(crash.users ?: 0, anr.users ?: 0).takeIf { it > 0 },
            days = crash.days.ifEmpty { anr.days },
        )
    }

    private data class Folded(val rate: Double?, val users: Long?, val days: List<String>)

    private suspend fun daily(packageName: String, set: MetricSetName, versionCode: String, days: Int): Folded {
        val latest = api.metricSet(packageName, set).freshnessInfo?.freshnesses
            ?.firstOrNull { it.aggregationPeriod == "DAILY" }?.latestEndTime
            ?: return Folded(null, null, emptyList())
        val end = LocalDate.of(latest.year ?: return Folded(null, null, emptyList()), latest.month ?: 1, latest.day ?: 1)
        val start = end.minusDays(days.toLong())
        val response = api.query(
            packageName, set,
            MetricSetQuery(
                timelineSpec = TimelineSpec("DAILY", start.toGoogle(), end.toGoogle()),
                dimensions = listOf("versionCode"),
                metrics = listOf(set.rateMetric, "distinctUsers"),
                filter = "versionCode = $versionCode",
            ),
        )
        return fold(response.rows, set.rateMetric, versionCode)
    }

    private fun fold(rows: List<MetricsRow>, rateMetric: String, versionCode: String): Folded {
        val mine = rows.filter { row ->
            val dim = row.dimensions.firstOrNull { it.dimension == "versionCode" }
            dim == null || (dim.int64Value ?: dim.stringValue) == versionCode
        }
        var weighted = 0.0
        var weight = 0L
        var maxUsers = 0L
        val days = mutableListOf<String>()
        for (row in mine) {
            val rate = row.metric(rateMetric) ?: continue
            val users = row.metric("distinctUsers")?.toLong() ?: 0L
            weighted += rate * users
            weight += users
            maxUsers = maxOf(maxUsers, users)
            row.startTime?.let { t -> days += "%04d-%02d-%02d".format(t.year ?: 0, t.month ?: 0, t.day ?: 0) }
        }
        val rate = if (weight > 0) toPercent(weighted / weight) else null
        return Folded(rate, maxUsers.takeIf { it > 0 }, days.sorted())
    }

    private fun MetricsRow.metric(name: String): Double? =
        metrics.firstOrNull { it.metric == name }?.decimalValue?.value?.takeIf { it.isNotBlank() }?.toDoubleOrNull()

    private fun LocalDate.toGoogle() = GoogleDateTime(year, monthValue, dayOfMonth, timeZone = TimeZoneId(PLAY_DAILY_TZ))

    companion object {
        /** The only time zone Play supports for DAILY data. */
        const val PLAY_DAILY_TZ = "America/Los_Angeles"

        /**
         * The reporting API documents rates as "percentage of distinct users" but returns them as a
         * fraction (0.0109 for 1.09%), going by Google's anomaly examples. UNCHECKED against a real
         * response: if your first real reading looks 100 times too small, this is the line to change.
         */
        internal fun toPercent(fraction: Double): Double = fraction * 100.0
    }
}
