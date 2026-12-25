package io.github.diasjakupov.releasewatch.mcp

import io.github.diasjakupov.releasewatch.AppGraph
import io.github.diasjakupov.releasewatch.domain.HealthReport
import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.release.NotConfiguredException
import io.github.diasjakupov.releasewatch.store.Store
import io.github.diasjakupov.releasewatch.watch.CarryOver
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

const val SERVER_NAME = "release-watch"
const val SERVER_VERSION = "0.2.0"

private val OutJson = Json { prettyPrint = true; encodeDefaults = true; explicitNulls = false }

/** Tool logic without the MCP plumbing, so it can be tested directly. */
class ToolHandlers(private val graph: AppGraph) {

    data class Out(val text: String, val isError: Boolean = false)

    @Serializable
    data class AppEntry(
        val id: String,
        val name: String,
        val platforms: List<Platform>,
        val sources: List<String>,
        val writes_enabled: Boolean,
    )

    @Serializable
    data class LogLine(val at: String, val app: String?, val platform: Platform?, val kind: String, val message: String)

    fun listApps(): Out {
        val c = graph.config
        val entries = c.apps.map { app ->
            val sources = buildList {
                if (graph.crashlyticsApi != null && (app.android?.firebaseAppId != null || app.ios?.firebaseAppId != null)) add("crashlytics")
                if (app.android != null && graph.playReporting != null) add("play_vitals")
                if (app.android != null && graph.playPublisher != null) add("play_track")
                if (app.ios != null && graph.appStore != null) add("app_store_connect")
                if (graph.sentry != null && (app.android?.sentryProject != null || app.ios?.sentryProject != null)) add("sentry")
                addAll(app.signals.map { c.sources.keyOf(it) }.distinct().filter { it in graph.signalSources })
            }
            AppEntry(app.id, app.name, graph.service.platforms(app), sources, c.server.allowWrites)
        }
        return encode(ListSerializer(AppEntry.serializer()), entries)
    }

    suspend fun releaseStatus(args: JsonObject?): Out = guard {
        val status = graph.service.status(args.str("app"), Platform.parse(args.str("platform")))
        encode(io.github.diasjakupov.releasewatch.domain.ReleaseStatus.serializer(), status)
    }

    suspend fun releaseHealth(args: JsonObject?): Out = guard {
        val version = args.optStr("version")
        val fresh = graph.service.health(args.str("app"), Platform.parse(args.str("platform")), version)
        // For the live release, an agent gets the same answer as the watcher.
        val report = if (version != null) fresh else CarryOver.apply(lastSnapshot(fresh), fresh)
        encode(io.github.diasjakupov.releasewatch.domain.HealthReport.serializer(), report)
    }

    /** Null when the history can't be read, e.g. a stdio run with no data folder: the live numbers still count. */
    private suspend fun lastSnapshot(report: HealthReport): Store.Snapshot? = try {
        graph.store.latestSnapshot(report.app, report.platform)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    suspend fun issue(args: JsonObject?): Out = guard {
        val d = graph.service.issue(args.str("app"), args.str("issue_id"), args.optStr("platform")?.let(Platform::parse))
        val json = buildJsonObject {
            put("issue", OutJson.encodeToJsonElement(io.github.diasjakupov.releasewatch.domain.IssueSummary.serializer(), d.summary))
            d.state?.let { put("state", it) }
            d.lastSeenVersion?.let { put("last_seen_version", it) }
            d.firstSeenTime?.let { put("first_seen", it) }
            d.lastSeenTime?.let { put("last_seen", it) }
            putJsonArray("stack") { d.stack.forEach { add(JsonPrimitive(it)) } }
        }
        Out(OutJson.encodeToString(JsonObject.serializer(), json))
    }

    suspend fun watchLog(args: JsonObject?): Out = guard {
        val app = args.optStr("app")?.let { graph.service.app(it).id }
        val limit = (args?.get("limit") as? JsonPrimitive)?.intOrNull?.coerceIn(1, 200) ?: 50
        val lines = graph.store.recentLog(app, limit).map {
            LogLine(it.at.toString(), it.app, it.platform, it.kind.name.lowercase(), it.message)
        }
        encode(ListSerializer(LogLine.serializer()), lines)
    }

    suspend fun haltRollout(args: JsonObject?) = guard { action(graph.actions.haltRollout(args.str("app"), args.confirm())) }

    suspend fun setRolloutPercentage(args: JsonObject?) = guard {
        val percent = (args?.get("percent") as? JsonPrimitive)?.doubleOrNull
            ?: throw IllegalArgumentException("percent is required, e.g. 20 for 20%")
        action(graph.actions.setRolloutPercentage(args.str("app"), percent, args.confirm()))
    }

    suspend fun pausePhasedRelease(args: JsonObject?) = guard { action(graph.actions.pausePhasedRelease(args.str("app"), args.confirm())) }
    suspend fun resumePhasedRelease(args: JsonObject?) = guard { action(graph.actions.resumePhasedRelease(args.str("app"), args.confirm())) }

    private fun action(r: io.github.diasjakupov.releasewatch.release.ActionResult) =
        encode(io.github.diasjakupov.releasewatch.release.ActionResult.serializer(), r)

    private fun <T> encode(serializer: KSerializer<T>, value: T) = Out(OutJson.encodeToString(serializer, value))

    private suspend fun guard(block: suspend () -> Out): Out = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: IllegalArgumentException) {
        Out(e.message ?: "bad arguments", isError = true)
    } catch (e: NotConfiguredException) {
        Out("Blocked on a credential: ${e.message}", isError = true)
    } catch (e: Exception) {
        Out("Failed: ${e.message ?: e::class.simpleName}", isError = true)
    }

    private fun JsonObject?.optStr(key: String): String? =
        (this?.get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject?.str(key: String): String = optStr(key) ?: throw IllegalArgumentException("$key is required")

    private fun JsonObject?.confirm(): Boolean = (this?.get("confirm") as? JsonPrimitive)?.booleanOrNull == true
}

/** Builds the MCP server with its nine tools. One server per session. */
fun buildMcpServer(graph: AppGraph): Server {
    val h = ToolHandlers(graph)
    val server = Server(
        Implementation(name = SERVER_NAME, version = SERVER_VERSION),
        ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false))),
        instructions = """
            Watches mobile releases (Google Play and App Store), their crash data (Crashlytics, Sentry, Play vitals)
            and any other numbers the server owner set up as signals (Grafana, Amplitude, other MCP servers).
            Start with list_apps. get_release_health gives one GO / HOLD / HALT verdict across all of them,
            with reasons that name their source, and the next step. Check gaps and unread before calling a GO complete.
            The four rollout tools change a live release: they are off unless the server owner enabled writes,
            and they only act when called with confirm: true. Call them without confirm first to see what would change,
            and ask the person before confirming.
        """.trimIndent(),
    )

    fun schema(vararg props: Pair<String, JsonObject>, required: List<String> = emptyList()) =
        ToolSchema(properties = JsonObject(props.toMap()), required = required.ifEmpty { null })

    fun str(description: String, enum: List<String>? = null) = buildJsonObject {
        put("type", "string"); put("description", description)
        enum?.let { values -> putJsonArray("enum") { values.forEach { add(JsonPrimitive(it)) } } }
    }
    fun num(description: String) = buildJsonObject { put("type", "number"); put("description", description) }
    fun int(description: String) = buildJsonObject { put("type", "integer"); put("description", description) }
    fun bool(description: String) = buildJsonObject { put("type", "boolean"); put("description", description) }

    val app = "app" to str("App id from list_apps, e.g. plimm")
    val platform = "platform" to str("android or ios", listOf("android", "ios"))
    val confirm = "confirm" to bool("Must be true to make the change. Without it, the tool only says what it would do.")

    fun result(out: ToolHandlers.Out) = CallToolResult(content = listOf(TextContent(out.text)), isError = out.isError)
    val read = ToolAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = true)
    fun write(title: String, idempotent: Boolean) =
        ToolAnnotations(title = title, readOnlyHint = false, destructiveHint = true, idempotentHint = idempotent, openWorldHint = true)

    server.addTool(
        name = "list_apps",
        description = "Lists the apps this server watches, their platforms, which data sources are connected, and whether rollout changes are enabled.",
        toolAnnotations = read.copy(title = "List apps"),
    ) { result(h.listApps()) }

    server.addTool(
        name = "get_release_status",
        description = "What the store says about the live release: version, build, rollout percentage, Play track state or App Store phased release state.",
        inputSchema = schema(app, platform, required = listOf("app", "platform")),
        toolAnnotations = read.copy(title = "Release status"),
    ) { result(h.releaseStatus(it.arguments)) }

    server.addTool(
        name = "get_release_health",
        description = "GO / HOLD / HALT for a release, with reasons, crash-free users versus the previous version, new or regressed " +
            "crashes, Play vitals, the app's Grafana, Amplitude and other signals, the rollout state and the suggested next step. " +
            "Defaults to the live version.",
        inputSchema = schema(app, platform,
            "version" to str("Optional. Display version like 3.2.0, or an Android version code. Defaults to the live release."),
            required = listOf("app", "platform")),
        toolAnnotations = read.copy(title = "Release health"),
    ) { result(h.releaseHealth(it.arguments)) }

    server.addTool(
        name = "get_issue",
        description = "Details of one Crashlytics issue: title, type, users affected, signals, versions and a short stack trace of a sample crash. Sentry issues have a url in the health report instead.",
        inputSchema = schema(app, "issue_id" to str("Crashlytics issue id"),
            "platform" to str("Optional. android or ios, if the app has both.", listOf("android", "ios")),
            required = listOf("app", "issue_id")),
        toolAnnotations = read.copy(title = "Crash issue"),
    ) { result(h.issue(it.arguments)) }

    server.addTool(
        name = "get_watch_log",
        description = "Recent entries of the watcher's log: scheduled checks, alerts sent or failed, errors and every rollout change attempt.",
        inputSchema = schema("app" to str("Optional. Only this app."), "limit" to int("Optional. 1 to 200, default 50.")),
        toolAnnotations = read.copy(title = "Watch log", openWorldHint = false),
    ) { result(h.watchLog(it.arguments)) }

    server.addTool(
        name = "halt_rollout",
        description = "Halts the staged rollout on the app's Play track. Off unless the server enables writes; acts only with confirm: true.",
        inputSchema = schema(app, confirm, required = listOf("app")),
        toolAnnotations = write("Halt Play rollout", idempotent = true),
    ) { result(h.haltRollout(it.arguments)) }

    server.addTool(
        name = "set_rollout_percentage",
        description = "Sets the share of users for the staged Play release (resumes a halted one). 100 completes the release. " +
            "Off unless the server enables writes; acts only with confirm: true.",
        inputSchema = schema(app, "percent" to num("Above 0 and at most 100, e.g. 20 for 20%."), confirm, required = listOf("app", "percent")),
        toolAnnotations = write("Set Play rollout", idempotent = true),
    ) { result(h.setRolloutPercentage(it.arguments)) }

    server.addTool(
        name = "pause_phased_release",
        description = "Pauses the App Store phased release of the live iOS version. Off unless the server enables writes; acts only with confirm: true.",
        inputSchema = schema(app, confirm, required = listOf("app")),
        toolAnnotations = write("Pause phased release", idempotent = true),
    ) { result(h.pausePhasedRelease(it.arguments)) }

    server.addTool(
        name = "resume_phased_release",
        description = "Resumes a paused App Store phased release. Off unless the server enables writes; acts only with confirm: true.",
        inputSchema = schema(app, confirm, required = listOf("app")),
        toolAnnotations = write("Resume phased release", idempotent = true),
    ) { result(h.resumePhasedRelease(it.arguments)) }

    return server
}

