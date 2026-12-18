package io.github.diasjakupov.releasewatch.config

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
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
}
