package io.github.diasjakupov.releasewatch

import io.github.diasjakupov.releasewatch.alerts.Notifier
import io.github.diasjakupov.releasewatch.alerts.SlackNotifier
import io.github.diasjakupov.releasewatch.alerts.TelegramNotifier
import io.github.diasjakupov.releasewatch.amplitude.AmplitudeSource
import io.github.diasjakupov.releasewatch.appstore.AppStoreConnectApi
import io.github.diasjakupov.releasewatch.appstore.AppStoreConnectJwt
import io.github.diasjakupov.releasewatch.config.Config
import io.github.diasjakupov.releasewatch.crashlytics.CrashlyticsApi
import io.github.diasjakupov.releasewatch.crashlytics.CrashlyticsSource
import io.github.diasjakupov.releasewatch.google.GoogleScopes
import io.github.diasjakupov.releasewatch.google.ServiceAccountTokenProvider
import io.github.diasjakupov.releasewatch.google.createApiClient
import io.github.diasjakupov.releasewatch.grafana.GrafanaSource
import io.github.diasjakupov.releasewatch.mcpsource.McpHttpClient
import io.github.diasjakupov.releasewatch.mcpsource.McpSource
import io.github.diasjakupov.releasewatch.play.PlayPublisherApi
import io.github.diasjakupov.releasewatch.play.PlayReportingApi
import io.github.diasjakupov.releasewatch.play.PlayVitalsSource
import io.github.diasjakupov.releasewatch.release.ReleaseActions
import io.github.diasjakupov.releasewatch.release.ReleaseService
import io.github.diasjakupov.releasewatch.sentry.SentrySource
import io.github.diasjakupov.releasewatch.sources.SignalSource
import io.github.diasjakupov.releasewatch.store.Store
import io.github.diasjakupov.releasewatch.watch.Watcher
import io.ktor.client.HttpClient
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.Path

/**
 * Composition root: builds every client from the config by hand.
 * A credential that is missing or can't be loaded leaves its client null and is listed in [credentialProblems];
 * the rest keeps working.
 */
class AppGraph(val config: Config, val http: HttpClient = createApiClient()) : AutoCloseable {
    /** Credential name to a reason that never includes the secret itself. */
    val credentialProblems = linkedMapOf<String, String>()

    val firebaseTokens: ServiceAccountTokenProvider? =
        loadKey("firebase_service_account", config.credentials.firebaseServiceAccount) {
            ServiceAccountTokenProvider(it, listOf(GoogleScopes.FIREBASE))
        }

    val playTokens: ServiceAccountTokenProvider? =
        loadKey("play_service_account", config.credentials.playServiceAccount) {
            ServiceAccountTokenProvider(it, listOf(GoogleScopes.PLAY_REPORTING, GoogleScopes.ANDROID_PUBLISHER))
        }

    val appStoreJwt: AppStoreConnectJwt? = config.credentials.appStoreConnect?.let { key ->
        loadKey("app_store_connect", key.privateKeyFile) {
            AppStoreConnectJwt(key.keyId, key.issuerId, AppStoreConnectJwt.readPrivateKey(it))
        }
    }

    val crashlyticsApi = firebaseTokens?.let { CrashlyticsApi(http, it) }
    val playReporting = playTokens?.let { PlayReportingApi(http, it) }
    val playPublisher = playTokens?.let { PlayPublisherApi(http, it) }
    val appStore = appStoreJwt?.let { AppStoreConnectApi(http, it) }

    val notifiers: List<Notifier> = buildList {
        config.alerts.slack?.let { slack ->
            readSecret("slack", slack.webhookUrlFile)?.let { add(SlackNotifier(http, it)) }
        }
        config.alerts.telegram?.let { tg ->
            readSecret("telegram", tg.botTokenFile)?.let { add(TelegramNotifier(http, it, tg.chatId)) }
        }
    }

    val sentry: SentrySource? = config.sources.sentry?.let { c ->
        readSecret("sentry", c.tokenFile)?.let { SentrySource(http, c, it) }
    }

    /** By type and connection name, e.g. "grafana.main". A connection whose key can't be read is left out. */
    val signalSources: Map<String, SignalSource> = buildMap {
        config.sources.grafana.forEach { (name, c) ->
            readSecret("grafana.$name", c.tokenFile)?.let { put("grafana.$name", GrafanaSource(http, it, c.url)) }
        }
        config.sources.amplitude.forEach { (name, c) ->
            val apiKey = readSecret("amplitude.$name", c.apiKeyFile)
            val secretKey = readSecret("amplitude.$name", c.secretKeyFile)
            if (apiKey != null && secretKey != null) put("amplitude.$name", AmplitudeSource(http, apiKey, secretKey, c.region.baseUrl))
        }
        config.sources.mcp.forEach { (name, c) ->
            val token = c.tokenFile?.let { readSecret("mcp.$name", it) ?: return@forEach }
            put("mcp.$name", McpSource(McpHttpClient(http, c.url, token)))
        }
    }

    private val storeLazy = lazy {
        if (config.storage.sqlitePath != ":memory:") Path(config.storage.sqlitePath).toAbsolutePath().parent?.let { Files.createDirectories(it) }
        Store(config.storage.sqlitePath)
    }
    val store: Store by storeLazy

    val service = ReleaseService(
        config = config,
        crashlytics = crashlyticsApi?.let { CrashlyticsSource(it) },
        playVitals = playReporting?.let { PlayVitalsSource(it) },
        playPublisher = playPublisher,
        appStore = appStore,
        sentry = sentry,
        signalSources = signalSources,
    )

    val actions: ReleaseActions by lazy { ReleaseActions(config, service, playPublisher, appStore, store) }
    val watcher: Watcher by lazy { Watcher(config, service, store, notifiers) }

    private fun <T> loadKey(name: String, file: String?, build: (Path) -> T): T? {
        if (file == null) return null
        val path = Path(file)
        if (!Files.isReadable(path)) {
            credentialProblems[name] = "file $file is missing or not readable"
            return null
        }
        return try {
            build(path)
        } catch (e: Exception) {
            // The parser's message can quote the file, so only the type is kept.
            credentialProblems[name] = "file $file could not be parsed (${e::class.simpleName})"
            null
        }
    }

    private fun readSecret(name: String, file: String): String? {
        val path = Path(file)
        if (!Files.isReadable(path)) {
            credentialProblems[name] = "file $file is missing or not readable"
            return null
        }
        val value = Files.readString(path).trim()
        if (value.isEmpty()) {
            credentialProblems[name] = "file $file is empty"
            return null
        }
        if (value.any { it.isWhitespace() || it.isISOControl() }) {
            credentialProblems[name] = "file $file should hold the secret on one line and nothing else"
            return null
        }
        return value
    }

    override fun close() {
        http.close()
        if (storeLazy.isInitialized()) runCatching { store.close() }
    }
}
