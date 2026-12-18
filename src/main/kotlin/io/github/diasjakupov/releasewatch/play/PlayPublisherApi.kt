package io.github.diasjakupov.releasewatch.play

import io.github.diasjakupov.releasewatch.google.AccessTokenProvider
import io.github.diasjakupov.releasewatch.google.ensureOk
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Google Play Android Publisher API v3, edits and tracks only.
 * Every read opens an edit and deletes it afterwards; nothing changes until commit.
 * Shapes follow Google's discovery document (fetched Dec 18, 2026). NOT YET RUN AGAINST THE REAL API.
 */
class PlayPublisherApi(
    private val http: HttpClient,
    private val tokens: AccessTokenProvider,
    private val baseUrl: String = "https://androidpublisher.googleapis.com/androidpublisher/v3",
) {
    suspend fun insertEdit(packageName: String): AppEdit =
        http.post("$baseUrl/applications/$packageName/edits") {
            bearerAuth(tokens.token())
            contentType(ContentType.Application.Json)
            setBody(JsonObject(emptyMap()))
        }.ensureOk(SERVICE).body()

    suspend fun deleteEdit(packageName: String, editId: String) {
        http.delete("$baseUrl/applications/$packageName/edits/$editId") { bearerAuth(tokens.token()) }
            .ensureOk(SERVICE)
    }

    /** Raw JSON so a write can send back every field it didn't mean to change. */
    suspend fun getTrackJson(packageName: String, editId: String, track: String): JsonObject =
        http.get("$baseUrl/applications/$packageName/edits/$editId/tracks/$track") { bearerAuth(tokens.token()) }
            .ensureOk(SERVICE).body()

    suspend fun updateTrackJson(packageName: String, editId: String, track: String, body: JsonObject): JsonObject =
        http.put("$baseUrl/applications/$packageName/edits/$editId/tracks/$track") {
            bearerAuth(tokens.token())
            contentType(ContentType.Application.Json)
            setBody(body)
        }.ensureOk(SERVICE).body()

    suspend fun commitEdit(packageName: String, editId: String): AppEdit =
        http.post("$baseUrl/applications/$packageName/edits/$editId:commit") { bearerAuth(tokens.token()) }
            .ensureOk(SERVICE).body()

    /** Opens an edit, runs [block], and always deletes the edit unless [block] committed it. */
    suspend fun <T> withEdit(packageName: String, block: suspend (editId: String) -> EditOutcome<T>): T {
        val edit = insertEdit(packageName)
        val id = edit.id ?: error("Play returned an edit without an id")
        var committed = false
        try {
            val outcome = block(id)
            committed = outcome.committed
            return outcome.value
        } finally {
            if (!committed) runCatching { deleteEdit(packageName, id) }
        }
    }

    data class EditOutcome<T>(val value: T, val committed: Boolean)

    companion object {
        const val SERVICE = "Google Play"
    }
}

@Serializable
data class AppEdit(val id: String? = null, val expiryTimeSeconds: String? = null)

@Serializable
data class Track(val track: String? = null, val releases: List<TrackRelease> = emptyList())

@Serializable
data class TrackRelease(
    val name: String? = null,
    val versionCodes: List<String> = emptyList(),
    val status: String? = null,
    val userFraction: Double? = null,
)
