package io.github.diasjakupov.releasewatch.http

import io.github.diasjakupov.releasewatch.AppGraph
import io.github.diasjakupov.releasewatch.mcp.buildMcpServer
import io.github.diasjakupov.releasewatch.security.TokenStore
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.header
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.modelcontextprotocol.kotlin.sdk.server.mcpStreamableHttp
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The HTTP side: MCP over Streamable HTTP at /mcp, a token-protected POST /check for
 * schedulers such as Cloud Scheduler, and an open GET /healthz that says nothing but "ok".
 * Every path except /healthz needs "Authorization: Bearer <token>".
 */
fun Application.releaseWatchModule(graph: AppGraph, token: String, runChecks: Boolean = true) {
    intercept(ApplicationCallPipeline.Plugins) {
        if (call.request.path() == "/healthz") return@intercept
        val header = call.request.header(HttpHeaders.Authorization)
        val given = header?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()
        if (!TokenStore.matches(token, given)) {
            call.response.header(HttpHeaders.WWWAuthenticate, "Bearer")
            call.respondText("Missing or wrong bearer token", ContentType.Text.Plain, HttpStatusCode.Unauthorized)
            finish()
        }
    }

    val configured = graph.config.server.allowedHosts
    val hosts = if (configured.isEmpty()) null else (configured + listOf("localhost", "127.0.0.1", "[::1]")).distinct()
    mcpStreamableHttp(path = "/mcp", enableDnsRebindingProtection = true, allowedHosts = hosts) {
        buildMcpServer(graph)
    }

    routing {
        get("/healthz") { call.respondText("ok") }
        post("/check") {
            if (!runChecks) {
                call.respondText("checks are disabled", status = HttpStatusCode.ServiceUnavailable)
                return@post
            }
            val outcomes = graph.watcher.checkAll()
            val body = buildJsonObject {
                put("checked", outcomes.size)
                put("results", buildJsonArray {
                    outcomes.forEach { o ->
                        add(buildJsonObject {
                            put("app", o.app)
                            put("platform", o.platform.id)
                            put("verdict", o.verdict?.name ?: "ERROR")
                            put("waiting_for_data", o.waitingForData)
                            put("alerted", o.alerted)
                            o.error?.let { put("error", JsonPrimitive(it)) }
                        })
                    }
                })
            }
            call.respondText(body.toString(), ContentType.Application.Json)
        }
    }
}
