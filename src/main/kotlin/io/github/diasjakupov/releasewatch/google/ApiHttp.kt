package io.github.diasjakupov.releasewatch.google

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json

val ApiJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

/** One HTTP client for all store APIs. Pass a MockEngine in tests. */
fun createApiClient(engine: HttpClientEngine = CIO.create()): HttpClient = HttpClient(engine) {
    expectSuccess = false
    install(ContentNegotiation) { json(ApiJson) }
    install(HttpTimeout) {
        requestTimeoutMillis = 30_000
        connectTimeoutMillis = 10_000
    }
}

/** A store API answered with an error. The message carries the status and a short, trimmed reason. */
class ApiException(val service: String, val status: Int, detail: String) :
    RuntimeException("$service returned HTTP $status: $detail")

suspend fun HttpResponse.ensureOk(service: String): HttpResponse {
    if (status.isSuccess()) return this
    throw ApiException(service, status.value, shortReason(bodyAsText()))
}

/**
 * Runs one request and its decoding. Errors from the HTTP client can quote the URL or a header, and either
 * may hold a key, so anything but an answered error is reduced to its type.
 */
suspend fun <T> guarded(service: String, block: suspend () -> T): T = try {
    block()
} catch (e: ApiException) {
    throw e
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    throw IllegalStateException("$service could not be reached or read (${e::class.simpleName})")
}

/** Pulls the message out of an error body, without echoing the whole response. */
internal fun shortReason(body: String): String {
    val message = Regex("\"(message|detail|title|error)\"\\s*:\\s*\"([^\"]{1,300})").find(body)?.groupValues?.get(2)
    return (message ?: body.take(200)).replace(Regex("\\s+"), " ").trim().ifEmpty { "no detail" }
}
