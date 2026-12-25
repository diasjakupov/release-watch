package io.github.diasjakupov.releasewatch.mcpsource

import io.github.diasjakupov.releasewatch.config.SignalConfig
import io.github.diasjakupov.releasewatch.google.ApiJson
import io.github.diasjakupov.releasewatch.sources.Measurement
import io.github.diasjakupov.releasewatch.sources.QueryTemplate
import io.github.diasjakupov.releasewatch.sources.ReleaseRef
import io.github.diasjakupov.releasewatch.sources.SignalSource
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.time.Duration

/**
 * Reads one number out of any other MCP server's tool, for telemetry that has no client of its own here.
 * Only tools their server marks read-only are called, and the tool name is fixed in the config, so
 * neither an agent nor the other server's answer can choose what runs.
 */
class McpSource(private val client: McpHttpClient) : SignalSource {

    override suspend fun measure(signal: SignalConfig, release: ReleaseRef, window: Duration): Measurement? {
        val q = signal.mcp!!
        val arguments = fill(ApiJson.parseToJsonElement(q.arguments), release, window).jsonObject
        val answer = client.session {
            requireReadOnly(tools(), q.tool)
            call(q.tool, arguments)
        }
        val value = numberAt(answer, q.valuePath) ?: return null
        val samples = q.samplesPath?.let { numberAt(answer, it) ?: 0.0 }
        return Measurement(value, samples)
    }

    override suspend fun probe(signals: List<SignalConfig>): String {
        val wanted = signals.mapNotNull { it.mcp?.tool }.distinct()
        val tools = client.session { tools() }
        wanted.forEach { requireReadOnly(tools, it) }
        return "connected, ${tools.size} tools" + if (wanted.isEmpty()) "; no signal uses it yet" else "; found ${wanted.joinToString()}, read-only"
    }

    private fun requireReadOnly(tools: List<McpHttpClient.Tool>, name: String) {
        val tool = tools.firstOrNull { it.name == name } ?: throw IllegalStateException("the MCP server has no tool named $name")
        check(tool.readOnly) { "$name is not marked read-only by its server, so release-watch won't call it" }
    }

    companion object {
        internal fun fill(element: JsonElement, release: ReleaseRef, window: Duration): JsonElement = when (element) {
            is JsonObject -> JsonObject(element.mapValues { fill(it.value, release, window) })
            is JsonArray -> JsonArray(element.map { fill(it, release, window) })
            is JsonPrimitive -> if (element.isString) JsonPrimitive(QueryTemplate.fill(element.content, release, window)) else element
        }

        /** Follows a path like data.0.value. Null when it leads nowhere, which reads as "no data". */
        internal fun numberAt(root: JsonElement, path: String?): Double? {
            var at: JsonElement = root
            for (key in path?.split('.').orEmpty()) {
                at = when (val here = at) {
                    is JsonObject -> here[key]
                    is JsonArray -> key.toIntOrNull()?.let(here::getOrNull)
                    else -> null
                } ?: return null
            }
            if (at is JsonNull) return null
            val text = (at as? JsonPrimitive)?.contentOrNull
                ?: throw IllegalStateException("${path ?: "the answer"} is not a number; set value_path to where the number is")
            val number = text.trim().toDoubleOrNull()
                ?: throw IllegalStateException("${path ?: "the answer"} is not a number: ${text.take(80)}")
            return number.takeIf { it.isFinite() }
        }
    }
}
