package io.github.diasjakupov.releasewatch.mcpsource

import io.github.diasjakupov.releasewatch.google.ApiJson
import io.github.diasjakupov.releasewatch.google.ensureOk
import io.github.diasjakupov.releasewatch.google.guarded
import io.github.diasjakupov.releasewatch.mcp.SERVER_VERSION
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.accept
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * The part of an MCP client that release-watch needs: open a session over Streamable HTTP, look a tool up,
 * call it, close. No server-to-client requests, no OAuth sign-in: a check runs with nobody there to sign in.
 */
class McpHttpClient(private val http: HttpClient, private val url: String, private val token: String?) {

    data class Tool(val name: String, val readOnly: Boolean)

    suspend fun <T> session(block: suspend Session.() -> T): T {
        val session = Session()
        session.initialize()
        try {
            return session.block()
        } finally {
            session.close()
        }
    }

    inner class Session internal constructor() {
        private var sessionId: String? = null
        private var protocol: String? = null
        private var nextId = 1

        internal suspend fun initialize() {
            val result = request("initialize", buildJsonObject {
                put("protocolVersion", PROTOCOL)
                putJsonObject("capabilities") {}
                putJsonObject("clientInfo") { put("name", "release-watch"); put("version", SERVER_VERSION) }
            })
            protocol = (result["protocolVersion"] as? JsonPrimitive)?.contentOrNull ?: PROTOCOL
            send(buildJsonObject { put("jsonrpc", "2.0"); put("method", "notifications/initialized") })
        }

        suspend fun tools(): List<Tool> {
            val found = mutableListOf<Tool>()
            var cursor: String? = null
            repeat(MAX_PAGES) {
                val result = request("tools/list", buildJsonObject { cursor?.let { put("cursor", it) } })
                (result["tools"] as? JsonArray).orEmpty().forEach { element ->
                    val tool = element as? JsonObject ?: return@forEach
                    val name = (tool["name"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
                    val hint = ((tool["annotations"] as? JsonObject)?.get("readOnlyHint") as? JsonPrimitive)?.booleanOrNull
                    found += Tool(name, hint == true)
                }
                cursor = (result["nextCursor"] as? JsonPrimitive)?.contentOrNull ?: return found
            }
            return found
        }

        /** The tool's answer: structured content when it has any, else its text, read as JSON where possible. */
        suspend fun call(tool: String, arguments: JsonObject): JsonElement {
            val result = request("tools/call", buildJsonObject { put("name", tool); put("arguments", arguments) })
            val text = (result["content"] as? JsonArray).orEmpty().firstNotNullOfOrNull { part ->
                ((part as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull
            }
            if ((result["isError"] as? JsonPrimitive)?.booleanOrNull == true) {
                throw IllegalStateException("$tool failed: ${text?.take(300) ?: "no detail"}")
            }
            (result["structuredContent"] as? JsonObject)?.let { return it }
            requireNotNull(text) { "$tool returned no text or structured content" }
            return runCatching { ApiJson.parseToJsonElement(text) }.getOrElse { JsonPrimitive(text) }
        }

        internal suspend fun close() {
            if (sessionId == null) return
            try {
                http.delete(url) { common() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The server drops idle sessions by itself.
            }
        }

        private suspend fun request(method: String, params: JsonObject): JsonObject {
            val id = nextId++
            val response = send(buildJsonObject {
                put("jsonrpc", "2.0"); put("id", id); put("method", method); put("params", params)
            })
            val message = messages(response).firstOrNull { (it["id"] as? JsonPrimitive)?.contentOrNull == id.toString() }
                ?: throw IllegalStateException("the MCP server sent no answer to $method")
            (message["error"] as? JsonObject)?.let { error ->
                throw IllegalStateException("$method failed: ${(error["message"] as? JsonPrimitive)?.contentOrNull?.take(300)}")
            }
            return message["result"]?.jsonObject ?: throw IllegalStateException("the MCP server's answer to $method has no result")
        }

        private suspend fun send(message: JsonObject): HttpResponse {
            val response = guarded("MCP server") {
                http.post(url) {
                    common()
                    contentType(ContentType.Application.Json)
                    setBody(message)
                }.ensureOk("MCP server")
            }
            response.headers[SESSION_HEADER]?.let { sessionId = it }
            return response
        }

        private fun HttpRequestBuilder.common() {
            token?.let { bearerAuth(it) }
            accept(ContentType.Application.Json)
            accept(ContentType.Text.EventStream)
            sessionId?.let { header(SESSION_HEADER, it) }
            protocol?.let { header("MCP-Protocol-Version", it) }
        }
    }

    internal companion object {
        const val PROTOCOL = "2025-06-18"
        const val SESSION_HEADER = "Mcp-Session-Id"
        const val MAX_PAGES = 20

        /** A server may answer with one JSON message or with an event stream that ends after the answer. */
        suspend fun messages(response: HttpResponse): List<JsonObject> {
            val body = response.bodyAsText()
            val isStream = response.headers["Content-Type"]?.startsWith("text/event-stream") == true
            val texts = if (isStream) events(body) else listOf(body)
            return texts.mapNotNull { runCatching { ApiJson.parseToJsonElement(it) }.getOrNull() as? JsonObject }
        }

        fun events(stream: String): List<String> = stream.replace("\r\n", "\n").split("\n\n").mapNotNull { event ->
            event.lines().filter { it.startsWith("data:") }.joinToString("\n") { it.removePrefix("data:").removePrefix(" ") }
                .takeIf { it.isNotBlank() }
        }
    }
}
