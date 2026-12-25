package io.github.diasjakupov.releasewatch.config

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The whole config file. Paths point at secret files that are mounted read-only;
 * the config itself never holds a secret, so it is safe to commit.
 */
@Serializable
data class Config(
    val server: ServerConfig = ServerConfig(),
    val watch: WatchConfig = WatchConfig(),
    val storage: StorageConfig = StorageConfig(),
    val credentials: CredentialsConfig = CredentialsConfig(),
    val sources: SourcesConfig = SourcesConfig(),
    val alerts: AlertsConfig = AlertsConfig(),
    val thresholds: Thresholds = Thresholds(),
    val apps: List<AppConfig>,
)

@Serializable
data class ServerConfig(
    /** Interface the HTTP transport binds to. Keep 127.0.0.1 unless you know why. */
    val host: String = "127.0.0.1",
    val port: Int = 8686,
    /** Where the bearer token is kept. Created with mode 600 on first start. */
    @SerialName("token_file") val tokenFile: String = "/data/token",
    /** Hosts accepted in the Host header (DNS rebinding protection). Empty means localhost only. */
    @SerialName("allowed_hosts") val allowedHosts: List<String> = emptyList(),
    /** Off by default. When off, the four rollout tools refuse to run. */
    @SerialName("allow_writes") val allowWrites: Boolean = false,
)

@Serializable
data class WatchConfig(
    val enabled: Boolean = true,
    @SerialName("interval_minutes") val intervalMinutes: Int = 60,
    /** Crashlytics look-back window for crash-free numbers. */
    @SerialName("window_hours") val windowHours: Int = 72,
)

@Serializable
data class StorageConfig(
    @SerialName("sqlite_path") val sqlitePath: String = "/data/release-watch.db",
)

@Serializable
data class CredentialsConfig(
    /** Service account JSON with Firebase Crashlytics Viewer. */
    @SerialName("firebase_service_account") val firebaseServiceAccount: String? = null,
    /** Service account JSON invited in Play Console. Can be the same file as Firebase's. */
    @SerialName("play_service_account") val playServiceAccount: String? = null,
    @SerialName("app_store_connect") val appStoreConnect: AppStoreConnectKey? = null,
)

@Serializable
data class AppStoreConnectKey(
    @SerialName("key_id") val keyId: String,
    @SerialName("issuer_id") val issuerId: String,
    @SerialName("private_key_file") val privateKeyFile: String,
)

@Serializable
data class AlertsConfig(
    val slack: SlackConfig? = null,
    val telegram: TelegramConfig? = null,
    /** Also post when a release goes back to GO after HOLD or HALT. */
    @SerialName("notify_recovery") val notifyRecovery: Boolean = true,
    /**
     * A version that flips between HOLD and GO around a threshold is not re-announced as HOLD
     * within this many hours of an earlier HOLD or HALT. HALT always alerts. 0 turns this off.
     */
    @SerialName("hold_repeat_hours") val holdRepeatHours: Int = 6,
)

@Serializable
data class SlackConfig(
    /** File that holds the incoming webhook URL. The URL is a secret, so it lives in a file. */
    @SerialName("webhook_url_file") val webhookUrlFile: String,
)

@Serializable
data class TelegramConfig(
    @SerialName("bot_token_file") val botTokenFile: String,
    @SerialName("chat_id") val chatId: String,
)

/**
 * Rules for GO / HOLD / HALT. Crash-free numbers are percentages (99.5 means 99.5%).
 * Play rates are percentages of users too (1.09 means 1.09%).
 */
@Serializable
data class Thresholds(
    /** Below this many users on the new version, the verdict is HOLD (waiting for data) and no alert is sent. */
    @SerialName("min_users") val minUsers: Long = 200,
    @SerialName("crash_free_users_hold") val crashFreeUsersHold: Double = 99.0,
    @SerialName("crash_free_users_halt") val crashFreeUsersHalt: Double = 98.0,
    /** Drop in crash-free users versus the previous version, in percentage points. */
    @SerialName("regression_hold_pp") val regressionHoldPp: Double = 0.3,
    @SerialName("regression_halt_pp") val regressionHaltPp: Double = 1.0,
    /** Play user-perceived crash rate. Play calls 1.09% "bad behaviour". */
    @SerialName("play_crash_rate_hold") val playCrashRateHold: Double = 0.8,
    @SerialName("play_crash_rate_halt") val playCrashRateHalt: Double = 1.09,
    /** Play user-perceived ANR rate. Play calls 0.47% "bad behaviour". */
    @SerialName("play_anr_rate_hold") val playAnrRateHold: Double = 0.35,
    @SerialName("play_anr_rate_halt") val playAnrRateHalt: Double = 0.47,
    /** A fatal issue first seen in this version and hitting at least this many users means HOLD. */
    @SerialName("new_issue_users_hold") val newIssueUsersHold: Long = 10,
    /** ... and at least this share of the version's users (percent) means HALT. */
    @SerialName("new_issue_share_halt") val newIssueShareHalt: Double = 1.0,
)

@Serializable
data class AppConfig(
    /** Short id the tools take, e.g. "plimm". */
    val id: String,
    val name: String = id,
    /** Firebase project id or number, shared by both platforms. */
    @SerialName("firebase_project") val firebaseProject: String? = null,
    val android: AndroidAppConfig? = null,
    val ios: IosAppConfig? = null,
    /** Extra numbers that count towards this app's verdict. */
    val signals: List<SignalConfig> = emptyList(),
)

@Serializable
data class AndroidAppConfig(
    @SerialName("package_name") val packageName: String,
    /** Firebase app id, e.g. 1:1234567890:android:abc123. */
    @SerialName("firebase_app_id") val firebaseAppId: String? = null,
    /** Sentry project id or slug. */
    @SerialName("sentry_project") val sentryProject: String? = null,
    /** Play track to watch. */
    val track: String = "production",
)

@Serializable
data class IosAppConfig(
    /** App Store Connect app id (the number in the App Store Connect URL). */
    @SerialName("app_store_id") val appStoreId: String,
    @SerialName("bundle_id") val bundleId: String? = null,
    @SerialName("firebase_app_id") val firebaseAppId: String? = null,
    /** Sentry project id or slug. */
    @SerialName("sentry_project") val sentryProject: String? = null,
)
