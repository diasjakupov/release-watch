package io.github.diasjakupov.releasewatch.security

import io.github.diasjakupov.releasewatch.AppGraph
import io.github.diasjakupov.releasewatch.crashlytics.CrashlyticsApi
import io.github.diasjakupov.releasewatch.play.MetricSetName
import kotlinx.coroutines.CancellationException
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Startup check: for each credential, first whether it is there, then whether it works,
 * using one cheap read. Prints names, files and outcomes, never a secret.
 */
class KeyCheck(private val graph: AppGraph) {

    enum class State { NOT_CONFIGURED, MISSING, OK, FAILED }

    data class Line(val name: String, val state: State, val detail: String) {
        override fun toString(): String {
            val mark = when (state) {
                State.OK -> "ok     "
                State.NOT_CONFIGURED -> "off    "
                State.MISSING -> "missing"
                State.FAILED -> "failed "
            }
            return "  [$mark] $name: $detail"
        }
    }

    suspend fun run(): List<Line> {
        val c = graph.config
        val lines = mutableListOf<Line>()

        lines += check("firebase_service_account", c.credentials.firebaseServiceAccount != null, graph.firebaseTokens != null) {
            val api = graph.crashlyticsApi!!
            val target = c.apps.asSequence().flatMap { app ->
                sequenceOf(app.android?.firebaseAppId, app.ios?.firebaseAppId).filterNotNull().map { app to it }
            }.firstOrNull() ?: return@check "loaded as ${graph.firebaseTokens?.clientEmail}; no firebase_app_id in the config to test with"
            val (app, appId) = target
            // Ask for the report the watcher really uses. reports.list only returns display names in its
            // default view, so it can't prove the report exists.
            val end = Instant.now().truncatedTo(ChronoUnit.HOURS)
            val report = api.getReport(
                app.firebaseProject!!, appId, CrashlyticsApi.REPORT_TOP_VERSIONS, end.minus(1, ChronoUnit.DAYS), end,
                errorTypes = listOf("FATAL"), pageSize = 1,
            )
            val note = report.groups.firstOrNull()?.metrics?.firstOrNull()?.let { m ->
                if (m.crashFreeUsersPercentage == null || m.totalUsersCount == null) "; note: topVersions came back without crash-free users or user counts, so verdicts will stay on waiting for data" else ""
            } ?: "; no crash data in the last 24 hours"
            "read Crashlytics ${CrashlyticsApi.REPORT_TOP_VERSIONS} for ${app.id} as ${graph.firebaseTokens?.clientEmail}$note"
        }

        lines += check("play_service_account", c.credentials.playServiceAccount != null, graph.playTokens != null) {
            val android = c.apps.firstNotNullOfOrNull { it.android }
                ?: return@check "loaded as ${graph.playTokens?.clientEmail}; no Android app in the config to test with"
            graph.playReporting!!.metricSet(android.packageName, MetricSetName.CRASH)
            val tracks = try {
                graph.playPublisher!!.withEdit(android.packageName) { editId ->
                    graph.playPublisher.getTrackJson(android.packageName, editId, android.track)
                    io.github.diasjakupov.releasewatch.play.PlayPublisherApi.EditOutcome("track ${android.track} readable", false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "vitals readable, but the track could not be read (${e.message}); release status needs 'View app information'"
            }
            "read vitals for ${android.packageName} as ${graph.playTokens?.clientEmail}; $tracks"
        }

        val asc = c.credentials.appStoreConnect
        lines += check("app_store_connect", asc != null, graph.appStoreJwt != null) {
            graph.appStore!!.ping()
            "listed apps with key ${asc!!.keyId}"
        }

        lines += check("sentry", c.sources.sentry != null, graph.sentry != null) {
            val (app, platform) = c.apps.asSequence().flatMap { app -> graph.service.platforms(app).map { app to it } }
                .firstOrNull { (app, platform) -> graph.sentry!!.missing(app, platform) == null }
                ?: return@check "token loaded; no sentry_project in the config to test with"
            graph.sentry!!.probe(app, platform)
        }
        val signals = c.apps.flatMap { it.signals }.groupBy { c.sources.keyOf(it) }
        val connections = c.sources.grafana.keys.map { "grafana.$it" } + c.sources.amplitude.keys.map { "amplitude.$it" } +
            c.sources.mcp.keys.map { "mcp.$it" }
        for (key in connections) {
            val source = graph.signalSources[key]
            lines += check(key, configured = true, loaded = source != null) { source!!.probe(signals[key].orEmpty()) }
        }

        lines += presence("slack", c.alerts.slack != null, graph.notifiers.any { it.name == "slack" })
        lines += presence("telegram", c.alerts.telegram != null, graph.notifiers.any { it.name == "telegram" })
        return lines
    }

    private suspend fun check(name: String, configured: Boolean, loaded: Boolean, probe: suspend () -> String): Line {
        if (!configured) return Line(name, State.NOT_CONFIGURED, "not set in the config")
        if (!loaded) return Line(name, State.MISSING, graph.credentialProblems[name] ?: "could not be loaded")
        return try {
            Line(name, State.OK, probe())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Line(name, State.FAILED, e.message ?: e::class.simpleName ?: "error")
        }
    }

    private fun presence(name: String, configured: Boolean, loaded: Boolean): Line = when {
        !configured -> Line(name, State.NOT_CONFIGURED, "not set in the config")
        !loaded -> Line(name, State.MISSING, graph.credentialProblems[name] ?: "could not be loaded")
        else -> Line(name, State.OK, "secret file present (not sent until the first alert)")
    }
}
