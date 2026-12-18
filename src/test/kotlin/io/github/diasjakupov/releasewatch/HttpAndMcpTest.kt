package io.github.diasjakupov.releasewatch

import io.github.diasjakupov.releasewatch.alerts.AlertMessage
import io.github.diasjakupov.releasewatch.alerts.SlackNotifier
import io.github.diasjakupov.releasewatch.alerts.TelegramNotifier
import io.github.diasjakupov.releasewatch.domain.Verdict
import io.github.diasjakupov.releasewatch.http.releaseWatchModule
import io.github.diasjakupov.releasewatch.mcp.ToolHandlers
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HttpAndMcpTest {
    private val token = "t".repeat(43)

    @Test fun `healthz is open, everything else needs the token`() = testApplication {
        val graph = AppGraph(testConfig())
        application { releaseWatchModule(graph, token) }
        assertEquals("ok", client.get("/healthz").bodyAsText())
        assertEquals(HttpStatusCode.Unauthorized, client.post("/mcp").status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/check") { bearerAuth("wrong") }.status)
    }

    @Test fun `MCP initialize and tools list over Streamable HTTP`() = testApplication {
        val graph = AppGraph(testConfig())
        application { releaseWatchModule(graph, token) }
        val init = client.post("/mcp") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, "application/json, text/event-stream"); header(HttpHeaders.Host, "127.0.0.1:8686")
            setBody("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"test","version":"1"}}}""")
        }
        val initBody = init.bodyAsText()
        assertEquals(HttpStatusCode.OK, init.status, initBody)
        assertTrue(initBody.contains("release-watch"), initBody)
        val session = init.headers["mcp-session-id"]!!

        client.post("/mcp") {
            bearerAuth(token); contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, "application/json, text/event-stream"); header(HttpHeaders.Host, "127.0.0.1:8686"); header("mcp-session-id", session)
            setBody("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        }
        val list = client.post("/mcp") {
            bearerAuth(token); contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, "application/json, text/event-stream"); header(HttpHeaders.Host, "127.0.0.1:8686"); header("mcp-session-id", session)
            setBody("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")
        }.bodyAsText()
        for (tool in listOf("list_apps", "get_release_status", "get_release_health", "get_issue", "get_watch_log",
            "halt_rollout", "set_rollout_percentage", "pause_phased_release", "resume_phased_release")) {
            assertTrue(list.contains("\"$tool\""), "missing $tool in $list")
        }
    }

    @Test fun `MCP refuses a foreign Host header even with the token`() = testApplication {
        val graph = AppGraph(testConfig())
        application { releaseWatchModule(graph, token) }
        val r = client.post("/mcp") {
            bearerAuth(token); contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, "application/json, text/event-stream"); header(HttpHeaders.Host, "evil.example:8686")
            setBody("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"t","version":"1"}}}""")
        }
        assertEquals(HttpStatusCode.Forbidden, r.status)
    }

    @Test fun `tools never echo key paths and report missing credentials plainly`() = runTest {
        val config = testConfig().let { it.copy(credentials = it.credentials.copy(playServiceAccount = "/keys/secret-play.json")) }
        val graph = AppGraph(config)
        assertTrue(graph.credentialProblems.containsKey("play_service_account"))
        val h = ToolHandlers(graph)
        val apps = h.listApps().text
        assertFalse(apps.contains("/keys/"), apps)
        assertTrue(apps.contains("\"writes_enabled\": false"), apps)
        val status = h.releaseStatus(JsonObject(mapOf("app" to JsonPrimitive("plimm"), "platform" to JsonPrimitive("android"))))
        assertTrue(status.isError)
        assertTrue(status.text.startsWith("Blocked on a credential"), status.text)
        val bad = h.releaseStatus(JsonObject(mapOf("app" to JsonPrimitive("nope"), "platform" to JsonPrimitive("android"))))
        assertTrue(bad.text.contains("Unknown app"), bad.text)
        val health = h.releaseHealth(JsonObject(mapOf("app" to JsonPrimitive("plimm"), "platform" to JsonPrimitive("ios"))))
        assertFalse(health.isError, health.text)
        assertTrue(health.text.contains("\"waiting_for_data\": true"), health.text)
        assertTrue(health.text.contains("gaps"), health.text)
        graph.close()
    }

    @Test fun `alert senders never leak the webhook or bot token in errors`() = runTest {
        val failing = io.github.diasjakupov.releasewatch.google.createApiClient(MockEngine { throw IOException("connect failed for https://hooks.slack.com/services/SECRET") })
        val msg = AlertMessage("HALT: Plimm Android 3.2.0", listOf("- reason"), Verdict.HALT)
        val e1 = assertFailsWith<RuntimeException> { SlackNotifier(failing, "https://hooks.slack.com/services/SECRET").send(msg) }
        assertFalse(e1.message!!.contains("SECRET"), e1.message)
        val e2 = assertFailsWith<RuntimeException> { TelegramNotifier(failing, "123:SECRET", "-1").send(msg) }
        assertFalse(e2.message!!.contains("SECRET"), e2.message)
    }

    @Test fun `telegram sends plain text to the chat`() = runTest {
        val server = FakeServer { json("""{"ok":true}""") }
        TelegramNotifier(server.client, "123:abc", "-1001", baseUrl = "https://tg.test").send(
            AlertMessage("HALT: Plimm iOS 3.2.0", listOf("- Crash-free users 97.00%"), Verdict.HALT))
        val call = server.seen.single()
        assertTrue(call.url.endsWith("/bot123:abc/sendMessage"), call.url)
        assertTrue(call.body!!.contains("\"chat_id\":\"-1001\"") && call.body!!.contains("HALT: Plimm iOS 3.2.0"), call.body)
    }
}
