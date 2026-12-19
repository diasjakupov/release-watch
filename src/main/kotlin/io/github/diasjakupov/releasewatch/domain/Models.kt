package io.github.diasjakupov.releasewatch.domain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class Platform {
    @SerialName("android") ANDROID,
    @SerialName("ios") IOS;

    val id: String get() = name.lowercase()

    companion object {
        fun parse(value: String): Platform = entries.firstOrNull { it.id == value.trim().lowercase() }
            ?: throw IllegalArgumentException("platform must be 'android' or 'ios', got '$value'")
    }
}

@Serializable
enum class Verdict(val severity: Int) {
    GO(0), HOLD(1), HALT(2);
}

/** What the store says about the live release. Fields that a platform doesn't have stay null. */
@Serializable
data class ReleaseStatus(
    val app: String,
    val platform: Platform,
    /** Display version, e.g. "3.2.0". */
    val version: String?,
    /** Android version code or iOS build number, when the store gives it. */
    val build: String? = null,
    /** Play: inProgress, halted, completed, draft. App Store: the version state, e.g. READY_FOR_DISTRIBUTION. */
    val state: String?,
    val track: String? = null,
    /** 0..100. Null when the store doesn't say (iOS without phased release). */
    @SerialName("rollout_percent") val rolloutPercent: Double? = null,
    /** App Store phased release: ACTIVE, PAUSED, COMPLETE, INACTIVE. */
    @SerialName("phased_release_state") val phasedReleaseState: String? = null,
    @SerialName("phased_release_day") val phasedReleaseDay: Int? = null,
    /** Other versions still on the track (Play keeps older releases while a new one rolls out). */
    @SerialName("other_releases") val otherReleases: List<String> = emptyList(),
)

@Serializable
data class VersionCrashStats(
    /** Crashlytics display name, e.g. "3.2.0 (412)". */
    @SerialName("display_name") val displayName: String,
    @SerialName("display_version") val displayVersion: String,
    @SerialName("build_version") val buildVersion: String?,
    @SerialName("crash_free_users") val crashFreeUsers: Double?,
    @SerialName("crash_free_sessions") val crashFreeSessions: Double?,
    @SerialName("total_users") val totalUsers: Long?,
    @SerialName("impacted_users") val impactedUsers: Long?,
)

@Serializable
data class IssueSummary(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    @SerialName("error_type") val errorType: String? = null,
    @SerialName("impacted_users") val impactedUsers: Long? = null,
    val events: Long? = null,
    @SerialName("first_seen_version") val firstSeenVersion: String? = null,
    val signals: List<String> = emptyList(),
    val url: String? = null,
) {
    val isFresh: Boolean get() = "SIGNAL_FRESH" in signals
    val isRegressed: Boolean get() = "SIGNAL_REGRESSED" in signals
}

@Serializable
data class PlayVitals(
    @SerialName("version_code") val versionCode: String,
    /** Percent of users, e.g. 0.42 means 0.42%. */
    @SerialName("user_perceived_crash_rate") val userPerceivedCrashRate: Double?,
    @SerialName("user_perceived_anr_rate") val userPerceivedAnrRate: Double?,
    @SerialName("distinct_users") val distinctUsers: Long?,
    /** Days covered, oldest first, as yyyy-mm-dd. */
    val days: List<String> = emptyList(),
)

/** Everything the rules look at for one release. */
@Serializable
data class HealthInput(
    val current: VersionCrashStats?,
    val previous: VersionCrashStats?,
    val issues: List<IssueSummary> = emptyList(),
    val vitals: PlayVitals? = null,
)

@Serializable
data class HealthReport(
    val app: String,
    val platform: Platform,
    val version: String?,
    val verdict: Verdict,
    val reasons: List<String>,
    @SerialName("next_action") val nextAction: String,
    /** True when the verdict is HOLD only because there is too little data yet. No alert is sent for it. */
    @SerialName("waiting_for_data") val waitingForData: Boolean = false,
    val current: VersionCrashStats? = null,
    val previous: VersionCrashStats? = null,
    @SerialName("new_or_regressed_issues") val newOrRegressedIssues: List<IssueSummary> = emptyList(),
    @SerialName("top_issues") val topIssues: List<IssueSummary> = emptyList(),
    val vitals: PlayVitals? = null,
    val status: ReleaseStatus? = null,
    /** Sources missing or failed during this check, e.g. "crashlytics: 403". */
    val gaps: List<String> = emptyList(),
    /** The subset of gaps that were calls that failed (not sources left out of the config). */
    @SerialName("source_errors") val sourceErrors: List<String> = emptyList(),
    @SerialName("checked_at") val checkedAt: String,
)
