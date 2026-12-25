package io.github.diasjakupov.releasewatch.grafana

import io.github.diasjakupov.releasewatch.config.SignalConfig
import io.github.diasjakupov.releasewatch.google.ensureOk
import io.github.diasjakupov.releasewatch.google.guarded
import io.github.diasjakupov.releasewatch.sources.Measurement
import io.github.diasjakupov.releasewatch.sources.QueryTemplate
import io.github.diasjakupov.releasewatch.sources.ReleaseRef
import io.github.diasjakupov.releasewatch.sources.SignalSource
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.time.Duration

/**
 * Asks a Prometheus data source through Grafana's own query endpoint (POST /api/ds/query), so the
 * Prometheus server doesn't have to be reachable from here. Run against a real Grafana on Dec 25, 2026.
 */
class GrafanaSource(private val http: HttpClient, private val token: String, url: String) : SignalSource {
    private val base = url.trimEnd('/')

    override suspend fun measure(signal: SignalConfig, release: ReleaseRef, window: Duration): Measurement? {
        val q = signal.grafana!!
        val value = instant(q.datasourceUid, QueryTemplate.fill(q.query, release, window)) ?: return null
        val samples = q.samplesQuery?.let { instant(q.datasourceUid, QueryTemplate.fill(it, release, window)) ?: 0.0 }
        return Measurement(value, samples)
    }

    override suspend fun probe(signals: List<SignalConfig>): String {
        val uids = signals.mapNotNull { it.grafana?.datasourceUid }.distinct()
        if (uids.isEmpty()) return "token loaded; no signal uses it yet"
        uids.forEach { instant(it, "vector(1)") }
        return "queried data source ${uids.joinToString()}"
    }

    private suspend fun instant(datasourceUid: String, expr: String): Double? {
        val response: QueryResponse = guarded("Grafana") {
            http.post("$base/api/ds/query") {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(QueryRequest(listOf(Query("A", Datasource(datasourceUid), expr))))
            }.ensureOk("Grafana").body()
        }
        val result = response.results["A"] ?: return null
        result.error?.let { throw IllegalStateException("Grafana could not run the query: ${it.take(300)}") }
        return singleNumber(result.frames)
    }

    @Serializable
    private data class QueryRequest(val queries: List<Query>, val from: String = "now-5m", val to: String = "now")

    @Serializable
    private data class Query(
        val refId: String,
        val datasource: Datasource,
        val expr: String,
        val instant: Boolean = true,
        val range: Boolean = false,
    )

    @Serializable
    private data class Datasource(val uid: String)

    @Serializable
    private data class QueryResponse(val results: Map<String, QueryResult> = emptyMap())

    @Serializable
    internal data class QueryResult(val frames: List<Frame> = emptyList(), val error: String? = null)

    @Serializable
    internal data class Frame(val schema: Schema? = null, val data: Data? = null)

    @Serializable
    internal data class Schema(val fields: List<Field> = emptyList())

    @Serializable
    internal data class Field(val name: String? = null, val type: String? = null)

    /** Column-wise: one array per field. NaN and infinity arrive as null. */
    @Serializable
    internal data class Data(val values: List<JsonArray> = emptyList())

    companion object {
        /** No rows or only NaN means no data. More than one number means the query must be aggregated. */
        internal fun singleNumber(frames: List<Frame>): Double? {
            val numbers = frames.flatMap { frame ->
                frame.schema?.fields.orEmpty().withIndex().filter { it.value.type == "number" }.flatMap { (i, _) ->
                    frame.data?.values?.getOrNull(i).orEmpty().map { (it as? JsonPrimitive)?.doubleOrNull }
                }
            }
            check(numbers.size <= 1) { "the query returned ${numbers.size} numbers; wrap it in sum() or max() so it returns one" }
            return numbers.singleOrNull()?.takeIf { it.isFinite() }
        }
    }
}
