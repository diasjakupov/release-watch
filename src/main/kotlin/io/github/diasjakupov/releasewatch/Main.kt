package io.github.diasjakupov.releasewatch

import io.github.diasjakupov.releasewatch.alerts.AlertMessage
import io.github.diasjakupov.releasewatch.config.Config
import io.github.diasjakupov.releasewatch.domain.Verdict
import io.github.diasjakupov.releasewatch.config.ConfigLoader
import io.github.diasjakupov.releasewatch.http.releaseWatchModule
import io.github.diasjakupov.releasewatch.mcp.SERVER_VERSION
import io.github.diasjakupov.releasewatch.mcp.buildMcpServer
import io.github.diasjakupov.releasewatch.security.KeyCheck
import io.github.diasjakupov.releasewatch.security.TokenStore
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.modelcontextprotocol.kotlin.sdk.server.StdioServerTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import java.nio.file.Paths
import kotlin.system.exitProcess

private const val USAGE = """release-watch $SERVER_VERSION

Usage: release-watch [command] [--config PATH]

Commands:
  serve        HTTP MCP server on the configured host and port, with the hourly watcher (default)
  stdio        MCP over stdin/stdout for local agents; no watcher, no HTTP
  check-keys   Check every credential, print the result, and exit (1 if any failed)
  check-once   Run one check of every app, print verdicts, reasons and signals, and exit
  test-alert   Send a test message to every configured alert channel, print the result, and exit

Config path: --config, else RELEASE_WATCH_CONFIG, else /config/config.yaml.
Overrides: RELEASE_WATCH_HOST, RELEASE_WATCH_PORT, RELEASE_WATCH_TOKEN.
"""

/** Logs and notices go to stderr so stdout stays clean for the stdio transport. */
private fun say(line: String) = System.err.println(line)

fun main(args: Array<String>) {
    // kotlin-logging (used by the MCP SDK) prints a startup line to stdout, which would break the stdio transport.
    System.setProperty("kotlin-logging.logStartupMessage", "false")
    val command = args.firstOrNull { !it.startsWith("-") && args.getOrNull(args.indexOf(it) - 1) != "--config" } ?: "serve"
    if (command in setOf("help", "-h", "--help") || "--help" in args || "-h" in args) {
        say(USAGE); return
    }
    val configPath = args.indexOf("--config").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }
        ?: System.getenv("RELEASE_WATCH_CONFIG") ?: "/config/config.yaml"

    val config = try {
        applyEnv(ConfigLoader.load(Paths.get(configPath)))
    } catch (e: Exception) {
        say("Could not load config $configPath:\n${e.message}")
        exitProcess(2)
    }

    val code = when (command) {
        "serve" -> serve(config)
        "stdio" -> stdio(config)
        "check-keys" -> checkKeys(config)
        "check-once" -> checkOnce(config)
        "test-alert" -> testAlert(config)
        else -> { say("Unknown command '$command'.\n\n$USAGE"); 2 }
    }
    if (code != 0) exitProcess(code)
}

private fun applyEnv(config: Config): Config {
    val host = System.getenv("RELEASE_WATCH_HOST")?.takeIf { it.isNotBlank() }
    val port = System.getenv("RELEASE_WATCH_PORT")?.toIntOrNull()
    return config.copy(server = config.server.copy(host = host ?: config.server.host, port = port ?: config.server.port))
}

private fun printKeyCheck(graph: AppGraph): Boolean = runBlocking {
    val lines = KeyCheck(graph).run()
    say("Credentials:")
    lines.forEach { say(it.toString()) }
    lines.none { it.state == KeyCheck.State.FAILED || it.state == KeyCheck.State.MISSING }
}

private fun serve(config: Config): Int {
    val graph = AppGraph(config)
    say("release-watch $SERVER_VERSION: ${config.apps.size} app(s), writes ${if (config.server.allowWrites) "ENABLED" else "off"}")
    printKeyCheck(graph)

    val token = TokenStore.load(Paths.get(config.server.tokenFile))
    when {
        token.fromEnv -> say("HTTP token: from RELEASE_WATCH_TOKEN")
        token.createdNow -> {
            say("HTTP token created and saved to ${config.server.tokenFile} (shown only this once):")
            say("  ${token.token}")
            say("Send it as the header: Authorization: Bearer <token>")
        }
        else -> say("HTTP token: read from ${config.server.tokenFile}")
    }
    if (config.server.host != "127.0.0.1" && config.server.host != "localhost") {
        say("Note: listening on ${config.server.host}. Keep the port off the public internet unless it sits behind TLS.")
    }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    if (config.watch.enabled) {
        graph.watcher.start(scope)
        say("Watcher: every ${config.watch.intervalMinutes} min")
    } else {
        say("Watcher: off (call POST /check from your scheduler)")
    }
    Runtime.getRuntime().addShutdownHook(Thread { scope.cancel(); graph.close() })

    say("MCP endpoint: http://${config.server.host}:${config.server.port}/mcp")
    embeddedServer(CIO, port = config.server.port, host = config.server.host) {
        releaseWatchModule(graph, token.token)
    }.start(wait = true)
    return 0
}

private fun stdio(config: Config): Int = runBlocking {
    val graph = AppGraph(config)
    val server = buildMcpServer(graph)
    val transport = StdioServerTransport(
        input = System.`in`.asSource().buffered(),
        output = System.out.asSink().buffered(),
    )
    val done = CompletableDeferred<Unit>()
    val session = server.createSession(transport)
    session.onClose { done.complete(Unit) }
    done.await()
    graph.close()
    0
}

private fun checkKeys(config: Config): Int = AppGraph(config).use { graph -> if (printKeyCheck(graph)) 0 else 1 }

private fun testAlert(config: Config): Int = AppGraph(config).use { graph ->
    if (graph.notifiers.isEmpty()) {
        say("No alert channel is set up (alerts.slack / alerts.telegram).")
        graph.credentialProblems.filterKeys { it == "slack" || it == "telegram" }.forEach { (k, v) -> say("  $k: $v") }
        return@use 1
    }
    val message = AlertMessage("release-watch test", listOf("- If you can read this, alerts work."), Verdict.GO)
    val failures = runBlocking {
        graph.notifiers.count { n ->
            try {
                n.send(message)
                say("  [ok     ] ${n.name}: sent")
                false
            } catch (e: Exception) {
                say("  [failed ] ${n.name}: ${e.message}")
                true
            }
        }
    }
    if (failures == 0) 0 else 1
}

private fun checkOnce(config: Config): Int = AppGraph(config).use { graph ->
    val outcomes = runBlocking { graph.watcher.checkAll() }
    outcomes.forEach { o ->
        val verdict = o.verdict?.name ?: "ERROR"
        val extra = when {
            o.error != null -> " (${o.error})"
            o.waitingForData -> " (waiting for data)"
            else -> ""
        }
        println("${o.app} ${o.platform.id}: $verdict$extra${if (o.alerted) ", alert sent" else ""}")
        o.report?.let { r ->
            r.reasons.forEach { println("  - $it") }
            r.signals.forEach { s ->
                val before = s.previousValue?.let { ", ${s.previousVersion}: $it" }.orEmpty()
                println("  signal ${s.key} = ${s.value?.let { "$it ${s.unit}" } ?: "no number"}$before${s.note?.let { " ($it)" }.orEmpty()}")
            }
            r.gaps.forEach { println("  gap ${it}") }
        }
    }
    if (outcomes.any { it.verdict == null }) 1 else 0
}
