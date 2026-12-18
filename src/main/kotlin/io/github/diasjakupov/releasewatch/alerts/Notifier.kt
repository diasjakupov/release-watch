package io.github.diasjakupov.releasewatch.alerts

import io.github.diasjakupov.releasewatch.domain.HealthReport
import io.github.diasjakupov.releasewatch.domain.Verdict
import io.github.diasjakupov.releasewatch.google.ApiException
import io.github.diasjakupov.releasewatch.google.ensureOk
import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.serialization.Serializable

/** Somewhere an alert can go. */
interface Notifier {
    val name: String
    suspend fun send(message: AlertMessage)
}

data class AlertMessage(val title: String, val lines: List<String>, val verdict: Verdict) {
    fun plainText(): String = (listOf(title) + lines).joinToString("\n")

    companion object {
        fun from(report: HealthReport, previous: Verdict?, appName: String): AlertMessage {
            val platform = if (report.platform.id == "ios") "iOS" else "Android"
            val title = when {
                report.verdict == Verdict.GO -> "GO again: $appName $platform ${report.version ?: ""}".trim()
                previous != null && previous != Verdict.GO -> "${report.verdict} (was $previous): $appName $platform ${report.version ?: ""}".trim()
                else -> "${report.verdict}: $appName $platform ${report.version ?: ""}".trim()
            }
            val lines = buildList {
                report.status?.rolloutPercent?.let { add("Rollout: ${trim(it)}%") }
                report.reasons.forEach { add("- $it") }
                report.newOrRegressedIssues.take(3).forEach { issue ->
                    add("Issue: ${issue.title}${issue.impactedUsers?.let { " ($it users)" } ?: ""}${issue.url?.let { " $it" } ?: ""}")
                }
                if (report.gaps.isNotEmpty()) add("Could not read: ${report.gaps.joinToString("; ")}")
                add("Next: ${report.nextAction}")
            }
            return AlertMessage(title, lines, report.verdict)
        }

        private fun trim(d: Double) = if (d % 1.0 == 0.0) d.toLong().toString() else "%.1f".format(d)
    }
}

/** Slack incoming webhook. The URL itself is the secret, read from a file. */
class SlackNotifier(private val http: HttpClient, private val webhookUrl: String) : Notifier {
    override val name = "slack"

    @Serializable
    private data class Payload(val text: String)

    override suspend fun send(message: AlertMessage) {
        val icon = when (message.verdict) {
            Verdict.HALT -> ":red_circle:"
            Verdict.HOLD -> ":large_yellow_circle:"
            Verdict.GO -> ":large_green_circle:"
        }
        val text = "$icon *${message.title}*\n" + message.lines.joinToString("\n")
        withoutSecretInErrors(name) {
            http.post(webhookUrl) {
                contentType(ContentType.Application.Json)
                setBody(Payload(text))
            }.ensureOk("Slack")
        }
    }
}

/** Telegram Bot API sendMessage, plain text so nothing in an issue title can break formatting. */
class TelegramNotifier(
    private val http: HttpClient,
    private val botToken: String,
    private val chatId: String,
    private val baseUrl: String = "https://api.telegram.org",
) : Notifier {
    override val name = "telegram"

    @Serializable
    private data class Payload(val chat_id: String, val text: String, val disable_web_page_preview: Boolean = true)

    override suspend fun send(message: AlertMessage) {
        withoutSecretInErrors(name) {
            http.post("$baseUrl/bot$botToken/sendMessage") {
                contentType(ContentType.Application.Json)
                setBody(Payload(chatId, message.plainText()))
            }.ensureOk("Telegram")
        }
    }
}

/**
 * Network errors from the HTTP client can quote the request URL, and here the URL holds the
 * secret (webhook URL, bot token). Replace them with an error that names only the failure type.
 */
internal suspend fun withoutSecretInErrors(service: String, block: suspend () -> Unit) {
    try {
        block()
    } catch (e: ApiException) {
        throw e
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        throw RuntimeException("$service request failed (${e::class.simpleName})")
    }
}
