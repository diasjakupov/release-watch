package io.github.diasjakupov.releasewatch.release

import io.github.diasjakupov.releasewatch.appstore.AppStoreConnectApi
import io.github.diasjakupov.releasewatch.config.Config
import io.github.diasjakupov.releasewatch.domain.Platform
import io.github.diasjakupov.releasewatch.play.PlayPublisherApi
import io.github.diasjakupov.releasewatch.store.Store
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale

/**
 * Every action ends with the same four lists, so an agent always knows what happened
 * and what is left for whom.
 */
@Serializable
data class ActionResult(
    val action: String,
    val app: String,
    val platform: Platform,
    val done: List<String> = emptyList(),
    @SerialName("blocked_on_credential") val blockedOnCredential: List<String> = emptyList(),
    @SerialName("needs_a_human") val needsHuman: List<String> = emptyList(),
    @SerialName("waiting_for_your_yes") val waitingForYes: List<String> = emptyList(),
)

/** A change that was worked out but not sent. */
data class PlannedChange(val description: String, val apply: suspend () -> Unit)

/**
 * The four write actions. Off unless server.allow_writes is true, and even then
 * nothing is sent without confirm = true. Every attempt is written to the watch log.
 */
class ReleaseActions(
    private val config: Config,
    private val service: ReleaseService,
    private val playPublisher: PlayPublisherApi?,
    private val appStore: AppStoreConnectApi?,
    private val store: Store,
) {
    suspend fun haltRollout(appId: String, confirm: Boolean) =
        run("halt_rollout", appId, Platform.ANDROID, confirm) { planPlay(appId) { haltTrack(it) } }

    suspend fun setRolloutPercentage(appId: String, percent: Double, confirm: Boolean) =
        run("set_rollout_percentage", appId, Platform.ANDROID, confirm) {
            require(percent > 0.0 && percent <= 100.0) { "percent must be above 0 and at most 100" }
            planPlay(appId) { setFractionTrack(it, percent) }
        }

    suspend fun pausePhasedRelease(appId: String, confirm: Boolean) =
        run("pause_phased_release", appId, Platform.IOS, confirm) { planPhased(appId, from = "ACTIVE", to = "PAUSED") }

    suspend fun resumePhasedRelease(appId: String, confirm: Boolean) =
        run("resume_phased_release", appId, Platform.IOS, confirm) { planPhased(appId, from = "PAUSED", to = "ACTIVE") }

    private suspend fun run(
        action: String,
        appId: String,
        platform: Platform,
        confirm: Boolean,
        plan: suspend () -> PlannedChange,
    ): ActionResult {
        val app = service.app(appId)
        val base = ActionResult(action, app.id, platform)
        if (!config.server.allowWrites) {
            store.log(app.id, platform, Store.LogKind.WRITE, "$action refused: writes are off")
            return base.copy(needsHuman = listOf(
                "Writes are off. To allow them, set server.allow_writes: true in the config and restart. " +
                    "Until then, do it by hand in ${console(platform)}.",
            ))
        }
        val change = try {
            plan()
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotConfiguredException) {
            return base.copy(blockedOnCredential = listOf(e.message ?: "missing credential"))
        } catch (e: NothingToChange) {
            return base.copy(needsHuman = listOf(e.message ?: "nothing to change"))
        } catch (e: Exception) {
            store.log(app.id, platform, Store.LogKind.ERROR, "$action failed while reading: ${e.message}")
            return base.copy(needsHuman = listOf("Could not read the current release: ${e.message}"))
        }
        if (!confirm) {
            return base.copy(waitingForYes = listOf("${change.description}. Call $action again with confirm: true to do it."))
        }
        return try {
            change.apply()
            store.log(app.id, platform, Store.LogKind.WRITE, "$action done: ${change.description}")
            base.copy(done = listOf(change.description))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            store.log(app.id, platform, Store.LogKind.WRITE, "$action failed: ${e.message}")
            base.copy(needsHuman = listOf("The store refused the change: ${e.message}. Nothing was changed; check ${console(platform)}."))
        }
    }

    private suspend fun planPlay(appId: String, edit: (JsonObject) -> Pair<JsonObject, String>): PlannedChange {
        val app = service.app(appId)
        val android = app.android ?: throw NothingToChange("${app.id} has no Android app in the config")
        val api = playPublisher ?: throw NotConfiguredException("No Play service account configured (credentials.play_service_account)")
        // Read and work out the change in a throwaway edit, then apply in a fresh edit so the
        // change is computed from the track as it is at that moment.
        val description = api.withEdit(android.packageName) { editId ->
            val track = api.getTrackJson(android.packageName, editId, android.track)
            PlayPublisherApi.EditOutcome(edit(track).second, committed = false)
        }
        return PlannedChange("${app.name} Android (${android.track}): $description") {
            api.withEdit(android.packageName) { editId ->
                val track = api.getTrackJson(android.packageName, editId, android.track)
                val (updated, _) = edit(track)
                api.updateTrackJson(android.packageName, editId, android.track, updated)
                api.commitEdit(android.packageName, editId)
                PlayPublisherApi.EditOutcome(Unit, committed = true)
            }
        }
    }

    private suspend fun planPhased(appId: String, from: String, to: String): PlannedChange {
        val app = service.app(appId)
        val ios = app.ios ?: throw NothingToChange("${app.id} has no iOS app in the config")
        val api = appStore ?: throw NotConfiguredException("No App Store Connect key configured (credentials.app_store_connect)")
        val live = api.versions(ios.appStoreId).firstOrNull { it.isLive }
            ?: throw NothingToChange("No live App Store version found for ${app.name}")
        val phasedId = live.phasedReleaseId
            ?: throw NothingToChange("${app.name} iOS ${live.versionString} has no phased release")
        if (live.phasedReleaseState != from) {
            throw NothingToChange("${app.name} iOS ${live.versionString} phased release is ${live.phasedReleaseState}, not $from, so there is nothing to change")
        }
        val verb = if (to == "PAUSED") "pause" else "resume"
        return PlannedChange("$verb the phased release of ${app.name} iOS ${live.versionString} (day ${live.phasedReleaseDay ?: "?"})") {
            api.setPhasedReleaseState(phasedId, to)
        }
    }

    private fun console(platform: Platform) = if (platform == Platform.ANDROID) "Play Console" else "App Store Connect"

    class NothingToChange(message: String) : RuntimeException(message)

    companion object {
        /** Halts the release that is rolling out. Leaves every other field as Play sent it. */
        internal fun haltTrack(track: JsonObject): Pair<JsonObject, String> {
            val releases = track.releases()
            val index = releases.indexOfFirst { it.str("status") == "inProgress" }
            if (index < 0) throw NothingToChange("No release is rolling out on this track (${statuses(releases)})")
            val release = releases[index]
            val updated = JsonObject(release + ("status" to JsonPrimitive("halted")))
            val percent = release.fraction()?.let { " at ${fmt(it * 100)}%" } ?: ""
            return track.withRelease(index, updated) to "halt the rollout of ${label(release)}$percent"
        }

        /**
         * Sets the share of users for the release that is rolling out or halted.
         * 100 completes the release; a halted release resumes at the new share.
         */
        internal fun setFractionTrack(track: JsonObject, percent: Double): Pair<JsonObject, String> {
            val releases = track.releases()
            val index = releases.indexOfFirst { it.str("status") == "inProgress" || it.str("status") == "halted" }
            if (index < 0) throw NothingToChange("No staged release on this track (${statuses(releases)})")
            val release = releases[index]
            val before = release.fraction()?.let { "${fmt(it * 100)}%" } ?: "unknown"
            val updated = if (percent >= 100.0) {
                JsonObject((release - "userFraction") + ("status" to JsonPrimitive("completed")))
            } else {
                JsonObject(release + mapOf(
                    "status" to JsonPrimitive("inProgress"),
                    "userFraction" to JsonPrimitive(percent / 100.0),
                ))
            }
            // A completed release replaces the older completed one, which Play expects to be dropped.
            var newReleases = releases.toMutableList().also { it[index] = updated }
            if (percent >= 100.0) newReleases = newReleases.filterIndexed { i, r -> i == index || r.str("status") != "completed" }.toMutableList()
            val wasHalted = if (release.str("status") == "halted") " (resumes a halted release)" else ""
            val text = if (percent >= 100.0) "release ${label(release)} to 100% of users$wasHalted"
            else "move ${label(release)} from $before to ${fmt(percent)}% of users$wasHalted"
            return JsonObject(track + ("releases" to JsonArray(newReleases))) to text
        }

        private fun JsonObject.releases(): List<JsonObject> =
            (this["releases"] as? JsonArray)?.map { it as JsonObject }.orEmpty()

        private fun JsonObject.withRelease(index: Int, release: JsonObject): JsonObject {
            val list = releases().toMutableList().also { it[index] = release }
            return JsonObject(this + ("releases" to JsonArray(list)))
        }

        private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
        private fun JsonObject.fraction(): Double? = str("userFraction")?.toDoubleOrNull()

        private fun label(release: JsonObject): String {
            val codes = (release["versionCodes"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
            val name = release.str("name")
            return when {
                name != null && codes.isNotEmpty() -> "$name (${codes.joinToString()})"
                name != null -> name
                else -> "version code ${codes.joinToString()}"
            }
        }

        private fun statuses(releases: List<JsonObject>) =
            if (releases.isEmpty()) "no releases" else releases.joinToString { "${label(it)}: ${it.str("status")}" }

        private fun fmt(d: Double) = if (d % 1.0 == 0.0) d.toLong().toString() else String.format(Locale.ROOT, "%.2f", d).trimEnd('0').trimEnd('.')

    }
}
