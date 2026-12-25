package io.github.diasjakupov.releasewatch.config

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.domain.SignalScope
import io.github.diasjakupov.releasewatch.google.ApiJson
import io.github.diasjakupov.releasewatch.sources.QueryTemplate
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path

object ConfigLoader {
    private val yaml = Yaml(configuration = YamlConfiguration(strictMode = true))

    fun load(path: Path): Config {
        require(Files.isRegularFile(path)) { "Config file not found: $path" }
        return parse(Files.readString(path))
    }

    fun parse(text: String): Config = yaml.decodeFromString(Config.serializer(), text).also(::validate)

    fun validate(config: Config) {
        val problems = buildList {
            if (config.apps.isEmpty()) add("apps: add at least one app")
            config.apps.groupBy { it.id }.filter { it.value.size > 1 }.keys.forEach { add("apps: id '$it' is used twice") }
            config.apps.forEach { app ->
                if (!app.id.matches(Regex("[a-z0-9][a-z0-9_-]*"))) add("apps.${app.id}: id may use a-z, 0-9, - and _ only")
                if (app.android == null && app.ios == null) add("apps.${app.id}: set android, ios or both")
                val usesCrashlytics = app.android?.firebaseAppId != null || app.ios?.firebaseAppId != null
                if (usesCrashlytics && app.firebaseProject == null) add("apps.${app.id}: firebase_project is needed for Crashlytics")
                val usesSentry = app.android?.sentryProject != null || app.ios?.sentryProject != null
                if (usesSentry && config.sources.sentry == null) add("apps.${app.id}: sentry_project needs sources.sentry")
                app.signals.groupBy { it.name }.filter { it.value.size > 1 }.keys.forEach { add("apps.${app.id}: signal '$it' is used twice") }
                app.signals.forEach { addAll(signalProblems(config, app.id, it)) }
            }
            with(config.sources) {
                (listOfNotNull(sentry?.url) + grafana.values.map { it.url } + mcp.values.map { it.url }).forEach { url ->
                    if (!url.matches(Regex("https?://[^@\\s]+"))) add("sources: every url must start with http:// or https:// and hold no user name or password")
                }
            }
            if (config.watch.intervalMinutes < 15) add("watch.interval_minutes: 15 or more (Play and Crashlytics data is not fresher than that)")
            if (config.server.port !in 1..65535) add("server.port: out of range")
            with(config.thresholds) {
                if (crashFreeUsersHalt > crashFreeUsersHold) add("thresholds: crash_free_users_halt must be at or below crash_free_users_hold")
                if (regressionHaltPp < regressionHoldPp) add("thresholds: regression_halt_pp must be at or above regression_hold_pp")
                if (playCrashRateHalt < playCrashRateHold) add("thresholds: play_crash_rate_halt must be at or above play_crash_rate_hold")
                if (playAnrRateHalt < playAnrRateHold) add("thresholds: play_anr_rate_halt must be at or above play_anr_rate_hold")
            }
        }
        require(problems.isEmpty()) { "Config problems:\n" + problems.joinToString("\n") { "  - $it" } }
    }

    private fun signalProblems(config: Config, appId: String, s: SignalConfig): List<String> = buildList {
        val at = "apps.$appId.signals '${s.name}'"
        if (listOfNotNull(s.grafana, s.amplitude, s.mcp).size != 1) {
            add("$at: set exactly one of grafana, amplitude and mcp")
            return@buildList
        }
        s.platforms.filter { p -> Platform.entries.none { it.id == p } }.forEach { add("$at: platforms may be android or ios, got '$it'") }

        val known = when (s.sourceType) {
            "grafana" -> config.sources.grafana.keys
            "amplitude" -> config.sources.amplitude.keys
            else -> config.sources.mcp.keys
        }
        val wanted = s.connection
        when {
            known.isEmpty() -> add("$at: add a connection under sources.${s.sourceType}")
            wanted != null && wanted !in known -> add("$at: connection '$wanted' is not under sources.${s.sourceType}")
            wanted == null && known.size > 1 -> add("$at: set connection, sources.${s.sourceType} has ${known.size} (${known.joinToString()})")
        }

        val tied = when {
            s.grafana != null -> QueryTemplate.tiesToVersion(s.grafana.query)
            s.amplitude != null -> QueryTemplate.tiesToVersion(s.amplitude.versionValue)
            else -> QueryTemplate.tiesToVersion(s.mcp!!.arguments)
        }
        val samples = s.grafana?.samplesQuery
        if (s.scope == SignalScope.VERSION) {
            if (!tied) add("$at: the query has no \$version or \$build, so it can't be tied to a release. Add one, or set scope: app")
            else if (samples != null && !QueryTemplate.tiesToVersion(samples)) add("$at: samples_query needs \$version or \$build too")
        } else {
            if (s.amplitude != null) add("$at: Amplitude signals are always per version, remove scope: app")
            if (tied) add("$at: scope is app, but the query uses \$version or \$build")
            if (s.halt != null || s.worseByHalt != null) add("$at: an app-wide number can't HALT one release, use hold only")
            if (s.worseByHold != null) add("$at: an app-wide number has no previous version to compare with, use hold only")
        }
        if (s.mcp != null && runCatching { ApiJson.parseToJsonElement(s.mcp.arguments) }.getOrNull() !is JsonObject) {
            add("$at: mcp.arguments must be a JSON object")
        }

        val hold = s.hold
        val halt = s.halt
        if (hold != null && halt != null) {
            if (s.badWhen == BadWhen.ABOVE && halt < hold) add("$at: halt must be at or above hold")
            if (s.badWhen == BadWhen.BELOW && halt > hold) add("$at: halt must be at or below hold")
        }
        if ((s.worseByHold ?: 1.0) <= 0 || (s.worseByHalt ?: 1.0) <= 0) add("$at: worse_by_hold and worse_by_halt must be above 0")
        if (s.worseByHold != null && s.worseByHalt != null && s.worseByHalt < s.worseByHold) add("$at: worse_by_halt must be at or above worse_by_hold")
        if (s.required && !s.hasLines) add("$at: required needs at least one line (hold, halt, worse_by_hold or worse_by_halt)")
    }
}
