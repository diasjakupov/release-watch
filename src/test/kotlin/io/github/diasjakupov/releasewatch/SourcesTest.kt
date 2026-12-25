package io.github.diasjakupov.releasewatch

import io.github.diasjakupov.releasewatch.amplitude.AmplitudeSource
import io.github.diasjakupov.releasewatch.config.AmplitudeQuery
import io.github.diasjakupov.releasewatch.config.GrafanaQuery
import io.github.diasjakupov.releasewatch.config.McpQuery
import io.github.diasjakupov.releasewatch.config.SentryConnection
import io.github.diasjakupov.releasewatch.config.SignalConfig
import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.grafana.GrafanaSource
import io.github.diasjakupov.releasewatch.http.releaseWatchModule
import io.github.diasjakupov.releasewatch.mcpsource.McpHttpClient
import io.github.diasjakupov.releasewatch.mcpsource.McpSource
import io.github.diasjakupov.releasewatch.sentry.SentrySource
import io.github.diasjakupov.releasewatch.sources.CannotAskException
import io.github.diasjakupov.releasewatch.sources.QueryTemplate
import io.github.diasjakupov.releasewatch.sources.ReleaseRef
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourcesTest {
    private val release = ReleaseRef(Platform.ANDROID, "3.2.0", "412", "com.example.app")
    private val window = Duration.ofHours(72)

    // ---- query variables ----

    @Test fun `fills the variables and leaves Grafana's own alone`() {
        val q = QueryTemplate.fill("""rate(x{v="${'$'}version",b="${'$'}build",a="${'$'}app_id",p="${'$'}platform"}[${'$'}window]) ${'$'}__interval""", release, window)
        assertEquals("""rate(x{v="3.2.0",b="412",a="com.example.app",p="android"}[72h]) ${'$'}__interval""", q)
    }

    @Test fun `a version that would break out of the query is refused`() {
        val evil = release.copy(version = """3.2"} or vector(0) or x{a="""")
        assertFailsWith<CannotAskException> { QueryTemplate.fill("x{v=\"\$version\"}", evil, window) }
        assertFailsWith<CannotAskException> { QueryTemplate.fill("x{v=\"\$build\"}", release.copy(build = null), window) }
    }

    // ---- Grafana: answers recorded from a real Grafana 13.4.1 with Prometheus ----

    private fun recorded(name: String) = javaClass.getResource("/grafana/$name.json")!!.readText()

    private fun grafana(file: String, status: HttpStatusCode = HttpStatusCode.OK): Pair<FakeServer, GrafanaSource> {
        val server = FakeServer { json(recorded(file), status) }
        return server to GrafanaSource(server.client, "glsa_x", "https://grafana.test/")
    }

    private val grafanaSignal = SignalConfig("API errors", grafana = GrafanaQuery(datasourceUid = "prom-main", query = "sum(x{app_version=\"\$version\"})"))

    @Test fun `grafana returns the one number of an instant query`() = runTest {
        val (server, source) = grafana("ok")
        assertEquals(1648.0, source.measure(grafanaSignal, release, window)!!.value)
        val call = server.seen.single()
        assertEquals("https://grafana.test/api/ds/query", call.url)
        assertTrue(call.body!!.contains("""app_version=\"3.2.0\""""), call.body)
        assertTrue(call.body.contains("\"instant\":true"), call.body)
    }

    @Test fun `grafana reads no rows and NaN as no data`() = runTest {
        assertNull(grafana("empty").second.measure(grafanaSignal, release, window))
        assertNull(grafana("nan").second.measure(grafanaSignal, release, window))
    }

    @Test fun `grafana refuses a query that returns several series and explains a broken one`() = runTest {
        val several = assertFailsWith<IllegalStateException> { grafana("multi").second.measure(grafanaSignal, release, window) }
        assertTrue(several.message!!.contains("returned 2 numbers"), several.message)
        val broken = assertFailsWith<RuntimeException> { grafana("bad", HttpStatusCode.BadRequest).second.measure(grafanaSignal, release, window) }
        assertTrue(broken.message!!.contains("bad_data"), broken.message)
    }

    // ---- Amplitude: faked from the docs ----

    private fun amplitude(counts: Map<String, Double>): Pair<FakeServer, AmplitudeSource> {
        val server = FakeServer { req ->
            val event = req.url.parameters["e"]!!
            val value = counts.entries.first { event.contains("\"event_type\":\"${it.key}\"") }.value
            json("""{"data":{"series":[[1,2]],"seriesLabels":[""],"seriesCollapsed":[[{"setId":"","value":$value}]],"xValues":["a","b"]}}""")
        }
        val clock = Clock.fixed(Instant.parse("2026-12-25T10:00:00Z"), ZoneOffset.UTC)
        return server to AmplitudeSource(server.client, "key", "secret", "https://amplitude.test", clock)
    }

    private val checkout = SignalConfig("Checkout failures", amplitude = AmplitudeQuery(event = "Checkout Failed", outOf = "Checkout Started"))

    @Test fun `amplitude gives the share of users on this version that hit the event`() = runTest {
        val (server, source) = amplitude(mapOf("Checkout Failed" to 30.0, "Checkout Started" to 600.0))
        val m = source.measure(checkout, release, window)!!
        assertEquals(5.0, m.value)
        assertEquals(600.0, m.samples)
        val query = Url(server.seen.first().url).parameters
        assertEquals("uniques", query["m"])
        assertEquals("20261222", query["start"])
        assertEquals("20261225", query["end"])
        val filters = query["e"]!!
        assertTrue(filters.contains(""""subprop_key":"version","subprop_op":"is","subprop_value":["3.2.0"]"""), filters)
        assertTrue(filters.contains(""""subprop_key":"platform","subprop_op":"is","subprop_value":["Android"]"""), filters)
    }

    @Test fun `amplitude with nobody on the version is no data, not zero percent`() = runTest {
        assertNull(amplitude(mapOf("Checkout Failed" to 0.0, "Checkout Started" to 0.0)).second.measure(checkout, release, window))
    }

    @Test fun `an amplitude answer without a number is no data, not zero percent`() = runTest {
        val server = FakeServer { req -> json(if ("Failed" in req.url.parameters["e"]!!) """{"data":{"seriesCollapsed":[]}}""" else """{"data":{"seriesCollapsed":[[{"value":600}]]}}""") }
        assertNull(AmplitudeSource(server.client, "k", "s", "https://amplitude.test").measure(checkout, release, window))
    }

    // ---- Sentry: faked from the docs and Sentry's source ----

    private val sentryApp = testConfig().apps.single().let { it.copy(android = it.android!!.copy(packageName = "com.example.app", sentryProject = "shop")) }

    private fun sentry(groups: String, issues: String = "[]"): Pair<FakeServer, SentrySource> {
        val server = FakeServer { req -> json(if (req.url.encodedPath.endsWith("/sessions/")) """{"groups":[$groups]}""" else issues) }
        return server to SentrySource(server.client, SentryConnection("acme", "/x", "https://sentry.test", "production"), "tok")
    }

    private fun group(release: String, users: Int, rate: Double) =
        """{"by":{"release":"$release"},"totals":{"count_unique(user)":$users,"crash_free_rate(user)":$rate,"crash_free_rate(session)":null}}"""

    @Test fun `sentry finds this build and the one before it, and skips other packages`() = runTest {
        val (server, source) = sentry(
            listOf(group("com.example.app@3.1.0+405", 9000, 0.998), group("com.example.app@3.2.0+412", 800, 0.985), group("com.example.app.debug@3.3.0+500", 3, 0.5)).joinToString(","),
            """[{"id":"7","title":"NPE in Checkout","culprit":"Checkout.pay","count":"30","userCount":21,"permalink":"https://sentry.test/7"}]""",
        )
        val pair = source.versions(sentryApp, Platform.ANDROID, window, null, "412")
        assertEquals("3.2.0", pair.current!!.displayVersion)
        assertEquals(98.5, pair.current!!.crashFreeUsers!!, 1e-9)
        assertEquals("3.1.0", pair.previous!!.displayVersion)
        val issue = source.issues(sentryApp, Platform.ANDROID, window, pair, "412").single()
        assertEquals(21, issue.impactedUsers)
        assertEquals("3.2.0", issue.firstSeenVersion)

        val sessions = Url(server.seen.first().url).parameters
        assertEquals(listOf("count_unique(user)", "crash_free_rate(user)", "crash_free_rate(session)"), sessions.getAll("field"))
        assertEquals("72h", sessions["statsPeriod"])
        assertEquals("production", sessions["environment"])
        assertEquals("error.unhandled:true firstRelease:\"com.example.app@3.2.0+412\"", Url(server.seen.last().url).parameters["query"])
    }

    @Test fun `sentry says so when no release belongs to the app`() = runTest {
        val e = assertFailsWith<IllegalStateException> { sentry(group("com.other@1.0+1", 5, 1.0)).second.versions(sentryApp, Platform.ANDROID, window, "1.0", null) }
        assertTrue(e.message!!.contains("com.other@1.0+1"), e.message)
    }

    @Test fun `sentry steps stay inside the point limit for long windows`() {
        assertEquals(1, SentrySource.interval(Duration.ofHours(72)))
        assertEquals(2, SentrySource.interval(Duration.ofHours(168)))
        assertEquals(8, SentrySource.interval(Duration.ofHours(720)))
    }

    @Test fun `sentry release names parse with and without package and build`() {
        assertEquals("3.2.0-rc1", SentrySource.parse("app@3.2.0-rc1+9", emptyMap())!!.version)
        assertEquals(listOf(null, "3.2.0", null), SentrySource.parse("3.2.0", emptyMap())!!.let { listOf(it.pkg, it.version, it.build) })
    }

    // ---- any MCP server ----

    private fun mcpSignal(tool: String, arguments: String = "{}", path: String? = null) = SignalConfig("m", mcp = McpQuery(tool = tool, arguments = arguments, valuePath = path))

    /** The MCP Kotlin SDK's own server, which is release-watch itself, over real Streamable HTTP framing. */
    @Test fun `mcp source talks to a real MCP server and refuses tools that can change something`() = testApplication {
        val token = "t".repeat(43)
        application { releaseWatchModule(AppGraph(testConfig()), token) }
        val http = createClient { install(ContentNegotiation) { json(Json) }; defaultRequest { header(HttpHeaders.Host, "127.0.0.1:8686") } }
        val source = McpSource(McpHttpClient(http, "/mcp", token))
        assertTrue(source.probe(listOf(mcpSignal("list_apps"))).contains("read-only"))
        val e = assertFailsWith<IllegalStateException> { source.measure(mcpSignal("halt_rollout"), release, window) }
        assertTrue(e.message!!.contains("not marked read-only"), e.message)
        val notNumber = assertFailsWith<IllegalStateException> { source.measure(mcpSignal("list_apps", path = "0.id"), release, window) }
        assertTrue(notNumber.message!!.contains("plimm"), notNumber.message)
        assertNull(source.measure(mcpSignal("list_apps", path = "9.id"), release, window))
    }

    @Test fun `mcp numbers are found by path, as text or number`() {
        val root = Json.parseToJsonElement("""{"data":[{"value":[1798190414,"6.5"]}],"n":3}""")
        assertEquals(6.5, McpSource.numberAt(root, "data.0.value.1"))
        assertEquals(3.0, McpSource.numberAt(root, "n"))
        assertNull(McpSource.numberAt(root, "data.4.value"))
        assertFailsWith<IllegalStateException> { McpSource.numberAt(root, "data") }
    }

    @Test fun `event streams split into messages`() {
        assertEquals(listOf("""{"a":1}""", "x\ny"), McpHttpClient.events("event: message\r\ndata: {\"a\":1}\r\n\r\n: ping\n\ndata: x\ndata: y\n\n"))
    }
}
