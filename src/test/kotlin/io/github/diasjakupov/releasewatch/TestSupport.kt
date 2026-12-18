package io.github.diasjakupov.releasewatch

import io.github.diasjakupov.releasewatch.config.AndroidAppConfig
import io.github.diasjakupov.releasewatch.config.AppConfig
import io.github.diasjakupov.releasewatch.config.Config
import io.github.diasjakupov.releasewatch.config.IosAppConfig
import io.github.diasjakupov.releasewatch.google.AccessTokenProvider
import io.github.diasjakupov.releasewatch.google.createApiClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf

val fakeTokens = AccessTokenProvider { "test-access-token" }

/** A request as the fake server saw it. */
data class Seen(val method: String, val url: String, val body: String?)

class FakeServer(private val routes: MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) {
    val seen = mutableListOf<Seen>()
    val client: HttpClient = createApiClient(MockEngine { request ->
        val body = (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString()
        seen += Seen(request.method.value, request.url.toString(), body)
        routes(request)
    })
}

fun MockRequestHandleScope.json(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
    respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))

fun testConfig(allowWrites: Boolean = false) = Config(
    server = io.github.diasjakupov.releasewatch.config.ServerConfig(allowWrites = allowWrites),
    storage = io.github.diasjakupov.releasewatch.config.StorageConfig(sqlitePath = ":memory:"),
    apps = listOf(
        AppConfig(
            id = "plimm",
            name = "Plimm",
            firebaseProject = "plimm-prod",
            android = AndroidAppConfig(packageName = "app.plimm", firebaseAppId = "1:111:android:aaa"),
            ios = IosAppConfig(appStoreId = "6400000000", firebaseAppId = "1:111:ios:bbb"),
        ),
    ),
)
