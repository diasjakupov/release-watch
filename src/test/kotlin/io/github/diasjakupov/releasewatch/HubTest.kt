package io.github.diasjakupov.releasewatch

import io.github.diasjakupov.releasewatch.config.ConfigLoader
import io.github.diasjakupov.releasewatch.config.GrafanaConnection
import io.github.diasjakupov.releasewatch.config.GrafanaQuery
import io.github.diasjakupov.releasewatch.config.SignalConfig
import io.github.diasjakupov.releasewatch.config.SourcesConfig
import io.github.diasjakupov.releasewatch.crashlytics.CrashlyticsApi
import io.github.diasjakupov.releasewatch.crashlytics.CrashlyticsSource
import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.domain.Verdict
import io.github.diasjakupov.releasewatch.domain.Versions
import io.github.diasjakupov.releasewatch.google.ApiJson
import io.github.diasjakupov.releasewatch.play.Track
import io.github.diasjakupov.releasewatch.release.ReleaseService
import io.github.diasjakupov.releasewatch.sources.Measurement
import io.github.diasjakupov.releasewatch.sources.ReleaseRef
import io.github.diasjakupov.releasewatch.sources.SignalSource
import io.github.diasjakupov.releasewatch.store.Store
import io.github.diasjakupov.releasewatch.watch.Watcher
import io.github.diasjakupov.releasewatch.config.McpQuery
import io.github.diasjakupov.releasewatch.config.SentryConnection
import io.github.diasjakupov.releasewatch.domain.HealthReport
import io.github.diasjakupov.releasewatch.domain.VersionCrashStats
import io.github.diasjakupov.releasewatch.google.createApiClient
import io.github.diasjakupov.releasewatch.grafana.GrafanaSource
import io.github.diasjakupov.releasewatch.mcpsource.McpHttpClient
import io.github.diasjakupov.releasewatch.mcpsource.McpSource
import io.github.diasjakupov.releasewatch.sentry.SentrySource
import io.github.diasjakupov.releasewatch.watch.CarryOver
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import kotlin.io.path.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The whole path from sources to a verdict, with one crash tool and one signal. */
class HubTest {
    private val crashlytics = FakeServer { req ->
        if (req.url.encodedPath.endsWith("/reports/topVersions")) json(
            """{"groups":[
              {"version":{"displayVersion":"3.2.0","buildVersion":"50","displayName":"3.2.0 (50)"},"metrics":[{"crashFreeUsersPercentage":99.8,"totalUsersCount":"5000"}]},
              {"version":{"displayVersion":"3.1.0","buildVersion":"44","displayName":"3.1.0 (44)"},"metrics":[{"crashFreeUsersPercentage":99.7,"totalUsersCount":"20000"}]}]}""",
        ) else json("""{"groups":[]}""")
    }

    private class FakeSignals : SignalSource {
        var values: Map<String?, Double> = emptyMap()
        var error: String? = null
        var samples = 1000.0
        val asked = mutableListOf<ReleaseRef>()
        override suspend fun measure(signal: SignalConfig, release: ReleaseRef, window: Duration): Measurement? {
            error?.let { throw IllegalStateException(it) }
            asked += release
            return values[release.version]?.let { Measurement(it, samples) }
        }
        override suspend fun probe(signals: List<SignalConfig>) = "ok"
    }

    private val fake = FakeSignals()
    private val signal = SignalConfig("API errors", hold = 2.0, halt = 5.0, grafana = GrafanaQuery(datasourceUid = "p", query = "x{v=\"\$version\"}"))
    private val config = testConfig().let { c ->
        c.copy(
            sources = SourcesConfig(grafana = mapOf("main" to GrafanaConnection("https://g", "/t"))),
            apps = c.apps.map { it.copy(android = null, signals = listOf(signal)) },
        )
    }
    private val service = ReleaseService(
        config, CrashlyticsSource(CrashlyticsApi(crashlytics.client, fakeTokens)), null, null, null, signalSources = mapOf("grafana.main" to fake),
    )

    @Test fun `the signal is asked for this version and the one before it`() = runTest {
        fake.values = mapOf("3.2.0" to 6.0, "3.1.0" to 0.5)
        val r = service.health("plimm", Platform.IOS)
        assertEquals(listOf<String?>("3.2.0", "3.1.0"), fake.asked.map { it.version })
        assertEquals(Verdict.HALT, r.verdict)
        assertEquals(0.5, r.signals.single().previousValue)
        assertEquals(mapOf("grafana: API errors" to Verdict.HALT), r.raisedBy)
    }

    @Test fun `no data for either version points at the version filter`() = runTest {
        val r = service.health("plimm", Platform.IOS)
        assertEquals(Verdict.GO, r.verdict)
        assertTrue(r.gaps.any { it.contains("check how the query picks the version") }, r.gaps.toString())
        assertEquals(listOf("grafana: API errors"), r.unread)
    }

    @Test fun `a source that goes silent after its HALT does not read as a recovery`() = runTest {
        Store(":memory:").use { store ->
            val watcher = Watcher(config, service, store, emptyList())
            fake.values = mapOf("3.2.0" to 6.0)
            assertEquals(Verdict.HALT, watcher.checkAll().single().verdict)

            fake.error = "Grafana returned HTTP 502"
            assertEquals(Verdict.HALT, watcher.checkAll().single().verdict)
            assertEquals(Verdict.HALT, store.latestSnapshot("plimm", Platform.IOS)!!.verdict)
            val report = watcher.checkAll().single().report!!
            assertTrue(report.reasons.first().startsWith("grafana: API errors said HALT earlier"), report.reasons.toString())
            assertTrue(report.nextAction.contains("pause_phased_release"))

            fake.error = null
            fake.values = mapOf("3.2.0" to 0.4)
            assertEquals(Verdict.GO, watcher.checkAll().single().verdict)
        }
    }

    @Test fun `losing the sample count after a HALT does not read as a recovery`() = runTest {
        Store(":memory:").use { store ->
            val watcher = Watcher(config, service, store, emptyList())
            fake.values = mapOf("3.2.0" to 60.0)
            assertEquals(Verdict.HALT, watcher.checkAll().single().verdict)
            fake.samples = 0.0
            assertEquals(Verdict.HALT, watcher.checkAll().single().verdict)
        }
    }

    @Test fun `a HALT ends when its own source recovers, even if another one is silent`() {
        val halt = report(mapOf("Crashlytics" to Verdict.HALT, "grafana: API errors" to Verdict.HOLD), Verdict.HALT)
        val previous = Store.Snapshot("plimm", Platform.IOS, "3.2.0", Instant.EPOCH, Verdict.HALT, false, ApiJson.encodeToString(HealthReport.serializer(), halt))
        val now = CarryOver.apply(previous, report(emptyMap(), Verdict.GO, unread = listOf("grafana: API errors")))
        assertEquals(Verdict.HOLD, now.verdict)
        // A silent source keeps its place while another one takes over the HALT.
        val taken = CarryOver.apply(previous, report(mapOf("grafana: API errors" to Verdict.HALT), Verdict.HALT, unread = listOf("Crashlytics")))
        assertEquals(mapOf("grafana: API errors" to Verdict.HALT, "Crashlytics" to Verdict.HALT), taken.raisedBy)
        // A new version starts clean.
        assertEquals(Verdict.GO, CarryOver.apply(previous, report(emptyMap(), Verdict.GO, listOf("Crashlytics")).copy(version = "3.3.0")).verdict)
    }

    private fun report(raisedBy: Map<String, Verdict>, verdict: Verdict, unread: List<String> = emptyList()) = HealthReport(
        app = "plimm", platform = Platform.IOS, version = "3.2.0", verdict = verdict, reasons = emptyList(), nextAction = "",
        raisedBy = raisedBy, unread = unread, checkedAt = "",
    )

    @Test fun `a crash tool whose key is missing is named, and both tools look at the same version`() = runTest {
        val app = config.apps.single().let { it.copy(ios = it.ios!!.copy(sentryProject = "shop")) }
        val withSentry = config.copy(apps = listOf(app))
        val api = CrashlyticsSource(CrashlyticsApi(crashlytics.client, fakeTokens))
        val missing = ReleaseService(withSentry, api, null, null, null).health("plimm", Platform.IOS)
        assertTrue("Sentry" in missing.unread, missing.unread.toString())
        assertTrue(missing.reasons.last().contains("Sentry"), missing.reasons.toString())

        // Sentry's newest release is a TestFlight 3.3.0. The store gave no version, so Crashlytics' 3.2.0 decides.
        val sentryServer = FakeServer { json("""{"groups":[{"by":{"release":"x@3.3.0+60"},"totals":{"count_unique(user)":900,"crash_free_rate(user)":0.9}}]}""") }
        val sentry = SentrySource(sentryServer.client, SentryConnection("acme", "/x"), "tok")
        val both = ReleaseService(withSentry, api, null, null, null, sentry = sentry).health("plimm", Platform.IOS)
        assertEquals("3.2.0", both.version)
        assertEquals(Verdict.GO, both.verdict)
    }

    @Test fun `a hotfix build is not judged on the crashes of the build it replaces`() {
        val old = VersionCrashStats("3.2.0 (412)", "3.2.0", "412", 95.0, null, 5000, null)
        assertNull(Versions.pair(listOf(old), Platform.ANDROID, "3.2.0", "413", exactBuild = true).current)
    }

    @Test fun `a key file with a stray line is refused, and no error quotes a key or a URL`() = runTest {
        val file = Files.createTempFile("rw", "token").also { it.writeText("glsa_SECRET\n# note") }
        val sources = SourcesConfig(grafana = mapOf("main" to GrafanaConnection("https://g", file.toString())))
        AppGraph(config.copy(sources = sources)).use { graph ->
            assertTrue(graph.signalSources.isEmpty())
            assertTrue("SECRET" !in graph.credentialProblems.getValue("grafana.main"))
        }
        val down = createApiClient(MockEngine { throw IOException("connect failed for https://g?key=SECRET") })
        val release = ReleaseRef(Platform.IOS, "3.2.0", null, null)
        for (source in listOf(GrafanaSource(down, "t", "https://g"), McpSource(McpHttpClient(down, "https://g?key=SECRET", "t")))) {
            val s = signal.copy(mcp = McpQuery(tool = "x"))
            val e = assertFailsWith<Exception> { source.measure(s, release, Duration.ofHours(72)) }
            assertTrue("SECRET" !in e.message!!, e.message)
        }
    }

    @Test fun `play release names give a version only when they hold one`() {
        assertEquals("3.2.0", Versions.fromPlayReleaseName("412 (3.2.0)"))
        assertEquals("3.2.0", Versions.fromPlayReleaseName("3.2.0"))
        assertNull(Versions.fromPlayReleaseName("Christmas release"))
    }

    @Test fun `play status names the version being replaced`() {
        val track = ApiJson.decodeFromString(Track.serializer(), """{"track":"production","releases":[
            {"name":"412 (3.2.0)","versionCodes":["412"],"status":"inProgress","userFraction":0.2},
            {"name":"405 (3.1.0)","versionCodes":["405"],"status":"completed"}]}""")
        val status = ReleaseService.androidStatusFrom("shop", "production", track)
        assertEquals("405", status.previousBuild)
        assertEquals("405 (3.1.0)", status.previousVersion)
    }

    // ---- config ----

    private fun yaml(signal: String) = """
        sources:
          grafana:
            main: {url: "https://g", token_file: /keys/g}
          amplitude:
            ios: {api_key_file: /keys/a, secret_key_file: /keys/b}
            android: {api_key_file: /keys/a, secret_key_file: /keys/b, region: eu}
        apps:
          - id: shop
            ios: {app_store_id: "1"}
            signals:
    """.trimIndent() + "\n" + signal.trimIndent().prependIndent("      ")

    private fun problems(signal: String) = assertFailsWith<IllegalArgumentException> { ConfigLoader.parse(yaml(signal)) }.message!!

    @Test fun `a full signal config parses`() {
        val c = ConfigLoader.parse(yaml("""
            - name: API errors
              hold: 2
              halt: 5
              grafana: {datasource_uid: p, query: 'x{v="${'$'}version"}'}
            - name: Checkout failures
              platforms: [ios]
              worse_by_hold: 1
              amplitude: {connection: ios, event: Checkout Failed, out_of: Checkout Started}
        """))
        val signals = c.apps.single().signals
        assertEquals("grafana.main", c.sources.keyOf(signals[0]))
        assertEquals("amplitude.ios", c.sources.keyOf(signals[1]))
        assertEquals("\$version", signals[1].amplitude!!.versionValue)
    }

    @Test fun `the examples in the docs and the commented ones in the example config parse`() {
        val blocks = Regex("```yaml\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(Path("docs/sources.md").readText()).map { it.groupValues[1] }.toList()
        val app = blocks[1].replace("    # android, ios ...", "    android: {package_name: com.example.app}")
        assertEquals(3, ConfigLoader.parse(blocks[0] + app).apps.single().signals.size)

        val lines = Path("config.example.yaml").readText().lines()
        val from = lines.indexOfFirst { it.startsWith("# sources:") }
        val to = lines.indexOfFirst { it.startsWith("alerts:") }
        val signals = lines.indexOfFirst { it.trim() == "# signals:" }
        val on = lines.mapIndexed { i, line -> if (i in from until to || i >= signals) line.replaceFirst("# ", "") else line }
        assertEquals(2, ConfigLoader.parse(on.joinToString("\n")).apps.single().signals.size)
    }

    @Test fun `config mistakes that would mislead a verdict are refused`() {
        assertTrue(problems("""- {name: a, hold: 1, grafana: {datasource_uid: p, query: "sum(x)"}}""").contains("can't be tied to a release"))
        assertTrue(problems("""- {name: a, scope: app, halt: 1, grafana: {datasource_uid: p, query: "sum(x)"}}""").contains("can't HALT one release"))
        assertTrue(problems("""- {name: a, hold: 5, halt: 1, grafana: {datasource_uid: p, query: "${'$'}build"}}""").contains("halt must be at or above hold"))
        assertTrue(problems("""- {name: a, amplitude: {event: x}}""").contains("set connection"))
        assertTrue(problems("""- {name: a, hold: 1}""").contains("exactly one of"))
        assertTrue(problems("""- {name: a, mcp: {tool: t, arguments: '{"v":"${'$'}version"}'}}""").contains("add a connection under sources.mcp"))
    }
}
