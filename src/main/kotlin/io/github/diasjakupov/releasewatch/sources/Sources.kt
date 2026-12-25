package io.github.diasjakupov.releasewatch.sources

import io.github.diasjakupov.releasewatch.config.AppConfig
import io.github.diasjakupov.releasewatch.config.SignalConfig
import io.github.diasjakupov.releasewatch.domain.IssueSummary
import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.domain.VersionPair
import java.time.Duration

/**
 * A tool that knows crash-free users per app version (Crashlytics, Sentry).
 * Every crash source is judged by the same thresholds.
 */
interface CrashSource {
    /** Shown in reasons, e.g. "Sentry". */
    val label: String

    /** Null when this app and platform is set up for the source, else what is missing. */
    fun missing(app: AppConfig, platform: Platform): String?

    suspend fun versions(app: AppConfig, platform: Platform, window: Duration, version: String?, build: String?): VersionPair

    /** Fatal issues of the current version in [pair], most users first. */
    suspend fun issues(app: AppConfig, platform: Platform, window: Duration, pair: VersionPair, build: String?): List<IssueSummary>
}

/** One release as a telemetry source needs to see it. */
data class ReleaseRef(val platform: Platform, val version: String?, val build: String?, val appId: String?)

/** @param samples what the value is based on (requests, users), null when unknown. */
data class Measurement(val value: Double, val samples: Double?)

/**
 * A tool that answers "what is this number for that version?" (Grafana, Amplitude, any MCP server).
 * To add one: implement this, give it a block in SignalConfig and build it in AppGraph.
 */
interface SignalSource {
    /** Null when the source has no data for this release, which is not an error. */
    suspend fun measure(signal: SignalConfig, release: ReleaseRef, window: Duration): Measurement?

    /** One cheap read that proves the connection and key work. Returns what it saw. */
    suspend fun probe(signals: List<SignalConfig>): String
}

/** A signal that can't be asked for this release, e.g. the query needs $build and the store gave none. */
class CannotAskException(message: String) : RuntimeException(message)

/**
 * Fills $version, $build, $platform, $app_id and $window in a query. Values come from a store, a crash
 * tool or the agent's own arguments, so anything that could break out of a quoted string is refused.
 */
object QueryTemplate {
    private val SAFE = Regex("""[A-Za-z0-9 ._+\-()]{1,100}""")
    private val VARIABLE = Regex("""\$(version|build|platform|app_id|window)\b""")

    fun tiesToVersion(text: String): Boolean = VARIABLE.findAll(text).any { it.groupValues[1] in setOf("version", "build") }

    fun fill(text: String, release: ReleaseRef, window: Duration): String = VARIABLE.replace(text) { match ->
        val name = match.groupValues[1]
        val value = when (name) {
            "version" -> release.version
            "build" -> release.build
            "platform" -> release.platform.id
            "app_id" -> release.appId
            else -> "${window.toHours()}h"
        } ?: throw CannotAskException("the query needs \$$name, and no source gave it for this release")
        if (!SAFE.matches(value)) throw CannotAskException("\$$name has characters that are not allowed in a query")
        value
    }
}
