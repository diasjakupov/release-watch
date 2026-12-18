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

/** Pulls the "message" out of a Google or Apple error body, without echoing the whole response. */
internal fun shortReason(body: String): String {
    val message = Regex("\"(message|detail|title)\"\\s*:\\s*\"([^\"]{1,300})").find(body)?.groupValues?.get(2)
    return (message ?: body.take(200)).replace(Regex("\\s+"), " ").trim().ifEmpty { "no detail" }
}
