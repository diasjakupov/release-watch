package io.github.diasjakupov.releasewatch.config

import io.github.diasjakupov.releasewatch.domain.SignalScope
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Connections to telemetry tools beyond the stores and Crashlytics. All read-only, all optional.
 * Grafana, Amplitude and MCP connections have a name, because one team can have several.
 */
@Serializable
data class SourcesConfig(
    val sentry: SentryConnection? = null,
    val grafana: Map<String, GrafanaConnection> = emptyMap(),
    val amplitude: Map<String, AmplitudeConnection> = emptyMap(),
    val mcp: Map<String, McpConnection> = emptyMap(),
) {
    /** The connection a signal uses, e.g. "grafana.main". The config loader has checked that it exists. */
    fun keyOf(signal: SignalConfig): String {
        val names = when (signal.sourceType) {
            "grafana" -> grafana.keys
            "amplitude" -> amplitude.keys
            else -> mcp.keys
        }
        return "${signal.sourceType}.${signal.connection ?: names.firstOrNull()}"
    }
}

@Serializable
data class SentryConnection(
    /** Organization slug. */
    val org: String,
    /** File with an auth token that has org:read and event:read. */
    @SerialName("token_file") val tokenFile: String,
    /** Change for EU data (https://de.sentry.io) or self-hosted Sentry. */
    val url: String = "https://sentry.io",
    /** Only count this environment, e.g. production. Null counts all. */
    val environment: String? = null,
)

@Serializable
data class GrafanaConnection(
    val url: String,
    /** File with a service account token. Viewer role, or datasources:query on the data sources used. */
    @SerialName("token_file") val tokenFile: String,
)

@Serializable
enum class AmplitudeRegion(val baseUrl: String) {
    @SerialName("us") US("https://amplitude.com"),
    @SerialName("eu") EU("https://analytics.eu.amplitude.com"),
}

/** Keys of one Amplitude project. */
@Serializable
data class AmplitudeConnection(
    @SerialName("api_key_file") val apiKeyFile: String,
    @SerialName("secret_key_file") val secretKeyFile: String,
    val region: AmplitudeRegion = AmplitudeRegion.US,
)

/** Any MCP server that speaks Streamable HTTP and takes a fixed bearer token (or none). */
@Serializable
data class McpConnection(
    val url: String,
    @SerialName("token_file") val tokenFile: String? = null,
)

@Serializable
enum class BadWhen {
    @SerialName("above") ABOVE,
    @SerialName("below") BELOW,
}

/**
 * One number to watch for an app, with its own lines. Exactly one of [grafana], [amplitude] and [mcp]
 * says where it comes from. With no lines set, the number is reported but never moves the verdict.
 */
@Serializable
data class SignalConfig(
    val name: String,
    val unit: String = "%",
    /** android, ios, or both when left out. */
    val platforms: List<String> = emptyList(),
    /** version: the query is filtered to one app version. app: it covers everyone, and can raise HOLD at most. */
    val scope: SignalScope = SignalScope.VERSION,
    @SerialName("bad_when") val badWhen: BadWhen = BadWhen.ABOVE,
    val hold: Double? = null,
    val halt: Double? = null,
    /** How much worse than the previous version, in the signal's own unit. */
    @SerialName("worse_by_hold") val worseByHold: Double? = null,
    @SerialName("worse_by_halt") val worseByHalt: Double? = null,
    /** Below this many samples the number isn't judged. Defaults to thresholds.min_users. */
    @SerialName("min_samples") val minSamples: Double? = null,
    /** When true, a missing number keeps the release at HOLD (waiting for data) instead of GO. */
    val required: Boolean = false,
    val grafana: GrafanaQuery? = null,
    val amplitude: AmplitudeQuery? = null,
    val mcp: McpQuery? = null,
) {
    val sourceType: String get() = when {
        grafana != null -> "grafana"
        amplitude != null -> "amplitude"
        else -> "mcp"
    }
    val hasLines: Boolean get() = listOfNotNull(hold, halt, worseByHold, worseByHalt).isNotEmpty()
    val connection: String? get() = grafana?.connection ?: amplitude?.connection ?: mcp?.connection
}

@Serializable
data class GrafanaQuery(
    /** Which entry of sources.grafana to use. Not needed when there is only one. */
    val connection: String? = null,
    @SerialName("datasource_uid") val datasourceUid: String,
    /** PromQL that returns exactly one number. May use $version, $build, $platform, $app_id and $window. */
    val query: String,
    /** PromQL for how many requests or users the number is based on. */
    @SerialName("samples_query") val samplesQuery: String? = null,
)

/** The share of users (or events) that did [event], out of those that did [outOf], on one app version. */
@Serializable
data class AmplitudeQuery(
    val connection: String? = null,
    val event: String,
    /** The event to divide by. _active means any active user of that version. */
    @SerialName("out_of") val outOf: String = "_active",
    val count: AmplitudeCount = AmplitudeCount.USERS,
    /** Amplitude's built-in app version is "version". Prefix a custom user property with gp:, e.g. gp:app_version. */
    @SerialName("version_property") val versionProperty: String = "version",
    /** What that property looks like, e.g. "$version ($build)". */
    @SerialName("version_value") val versionValue: String = "\$version",
    /** Also filter on Amplitude's platform property (Android or iOS). Turn off if you overwrite it. */
    @SerialName("match_platform") val matchPlatform: Boolean = true,
)

@Serializable
enum class AmplitudeCount(val metric: String) {
    @SerialName("users") USERS("uniques"),
    @SerialName("events") EVENTS("totals"),
}

@Serializable
data class McpQuery(
    val connection: String? = null,
    /** The tool to call. It must be marked read-only by its server. */
    val tool: String,
    /** The tool's arguments as JSON text. Strings in it may use $version, $build, $platform, $app_id and $window. */
    val arguments: String = "{}",
    /** Where the number is in the answer, e.g. data.0.value. Leave out if the answer is just a number. */
    @SerialName("value_path") val valuePath: String? = null,
    @SerialName("samples_path") val samplesPath: String? = null,
)
