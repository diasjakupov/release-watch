package io.github.diasjakupov.releasewatch.amplitude

import io.github.diasjakupov.releasewatch.config.AmplitudeQuery
import io.github.diasjakupov.releasewatch.config.SignalConfig
import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.google.ensureOk
import io.github.diasjakupov.releasewatch.google.guarded
import io.github.diasjakupov.releasewatch.sources.Measurement
import io.github.diasjakupov.releasewatch.sources.QueryTemplate
import io.github.diasjakupov.releasewatch.sources.ReleaseRef
import io.github.diasjakupov.releasewatch.sources.SignalSource
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.basicAuth
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Amplitude's Dashboard REST API, event segmentation. Shapes follow Amplitude's docs (read Dec 25, 2026).
 * NOT YET RUN AGAINST THE REAL API.
 *
 * A raw event count grows with the rollout, so a signal is always a share: how many users of this version
 * did [AmplitudeQuery.event], out of those that did [AmplitudeQuery.outOf].
 * Cost is 10 per call against an hourly budget of 108,000; one signal makes at most 4 calls per check.
 */
class AmplitudeSource(
    private val http: HttpClient,
    private val apiKey: String,
    private val secretKey: String,
    private val baseUrl: String,
    private val clock: Clock = Clock.systemUTC(),
) : SignalSource {

    override suspend fun measure(signal: SignalConfig, release: ReleaseRef, window: Duration): Measurement? {
        val q = signal.amplitude!!
        val version = QueryTemplate.fill(q.versionValue, release, window)
        val total = count(q.outOf, q, version, release.platform, window) ?: return null
        if (total <= 0) return null
        // An answer without a number is not zero: reading it as 0% would call a broken query healthy.
        val hits = count(q.event, q, version, release.platform, window) ?: return null
        return Measurement(hits * 100.0 / total, total)
    }

    override suspend fun probe(signals: List<SignalConfig>): String {
        val events = signals.mapNotNull { it.amplitude }.flatMap { listOf(it.event, it.outOf) }.distinct()
        if (events.isEmpty()) return "keys loaded; no signal uses them yet"
        // An unknown event name comes back as an error or as zero, so name the ones with no users at all.
        val empty = events.filter { (total(event(it), "uniques", Duration.ofDays(7)) ?: 0.0) <= 0.0 }
        return "read ${events.size} event(s)" +
            if (empty.isEmpty()) "" else "; no users in the last 7 days for ${empty.joinToString()}, check the event name"
    }

    private suspend fun count(name: String, q: AmplitudeQuery, version: String, platform: Platform, window: Duration): Double? {
        val filters = buildList {
            add(q.versionProperty to version)
            if (q.matchPlatform) add("platform" to if (platform == Platform.ANDROID) "Android" else "iOS")
        }
        return total(event(name, filters), q.count.metric, window)
    }

    private fun event(name: String, userFilters: List<Pair<String, String>> = emptyList()): JsonObject = buildJsonObject {
        put("event_type", name)
        putJsonArray("filters") {
            userFilters.forEach { (key, value) ->
                addJsonObject {
                    put("subprop_type", "user")
                    put("subprop_key", key)
                    put("subprop_op", "is")
                    putJsonArray("subprop_value") { add(value) }
                }
            }
        }
    }

    /** The whole window as one number. For users, days can't be added up, so only Amplitude's own total counts. */
    private suspend fun total(event: JsonObject, metric: String, window: Duration): Double? {
        val end = LocalDate.now(clock.withZone(ZoneOffset.UTC))
        val start = end.minusDays(((window.toHours() + 23) / 24).coerceAtLeast(1))
        val response: Segmentation = guarded("Amplitude") {
            http.get("$baseUrl/api/2/events/segmentation") {
                basicAuth(apiKey, secretKey)
                parameter("e", event.toString())
                parameter("m", metric)
                parameter("start", DAY.format(start))
                parameter("end", DAY.format(end))
            }.ensureOk("Amplitude").body()
        }
        return response.data?.seriesCollapsed?.firstOrNull()?.firstOrNull()?.value
    }

    @Serializable
    private data class Segmentation(val data: SegmentationData? = null)

    @Serializable
    private data class SegmentationData(val seriesCollapsed: List<List<Collapsed>> = emptyList())

    @Serializable
    private data class Collapsed(val value: Double? = null)

    private companion object {
        val DAY: DateTimeFormatter = DateTimeFormatter.BASIC_ISO_DATE
    }
}
