package io.github.diasjakupov.releasewatch.appstore

import io.github.diasjakupov.releasewatch.google.AccessTokenProvider
import io.github.diasjakupov.releasewatch.google.ensureOk
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.patch
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * App Store Connect API: versions and phased release only.
 * Shapes follow Apple's published API reference as of 2026. NOT YET RUN AGAINST THE REAL API.
 */
class AppStoreConnectApi(
    private val http: HttpClient,
    private val tokens: AccessTokenProvider,
    private val baseUrl: String = "https://api.appstoreconnect.apple.com/v1",
) {
    /** Cheap call used by the startup key check. */
    suspend fun ping() {
        http.get("$baseUrl/apps") {
            bearerAuth(tokens.token())
            parameter("limit", 1)
            parameter("fields[apps]", "bundleId")
        }.ensureOk(SERVICE)
    }

    /**
     * iOS versions of an app with their phased release, newest first. Apple doesn't document the
     * order of this list and has no sort parameter, so read up to its maximum page and sort here.
     */
    suspend fun versions(appId: String, limit: Int = 200): List<AppStoreVersionInfo> {
        val doc: VersionsDocument = http.get("$baseUrl/apps/$appId/appStoreVersions") {
            bearerAuth(tokens.token())
            parameter("filter[platform]", "IOS")
            parameter("limit", limit)
            parameter("include", "appStoreVersionPhasedRelease")
            parameter("fields[appStoreVersions]", "versionString,appStoreState,appVersionState,releaseType,createdDate,appStoreVersionPhasedRelease")
            parameter("fields[appStoreVersionPhasedReleases]", "phasedReleaseState,startDate,totalPauseDuration,currentDayNumber")
        }.ensureOk(SERVICE).body()

        val phased = doc.included.filter { it.type == PHASED_TYPE }.associateBy { it.id }
        return doc.data.map { v ->
            val prId = v.relationships?.appStoreVersionPhasedRelease?.data?.id
            val pr = prId?.let { phased[it] }
            AppStoreVersionInfo(
                id = v.id,
                versionString = v.attributes.versionString,
                state = v.attributes.appVersionState ?: v.attributes.appStoreState,
                createdDate = v.attributes.createdDate,
                phasedReleaseId = pr?.id ?: prId,
                phasedReleaseState = pr?.attributes?.phasedReleaseState,
                phasedReleaseDay = pr?.attributes?.currentDayNumber,
                phasedReleaseStart = pr?.attributes?.startDate,
            )
        }.sortedByDescending { it.createdDate.orEmpty() }
    }

    /** Sets PAUSED or ACTIVE. Apple allows a pause of up to 30 days in total. */
    suspend fun setPhasedReleaseState(phasedReleaseId: String, state: String): PhasedReleaseAttributes {
        val response: PhasedReleaseDocument = http.patch("$baseUrl/appStoreVersionPhasedReleases/$phasedReleaseId") {
            bearerAuth(tokens.token())
            contentType(ContentType.Application.Json)
            setBody(PhasedReleaseUpdate(PhasedReleaseUpdate.Data(id = phasedReleaseId, attributes = PhasedReleaseUpdate.Attributes(state))))
        }.ensureOk(SERVICE).body()
        return response.data.attributes ?: PhasedReleaseAttributes(phasedReleaseState = state)
    }

    companion object {
        const val SERVICE = "App Store Connect"
        const val PHASED_TYPE = "appStoreVersionPhasedReleases"

        /** Share of users on automatic updates by phased release day (Apple's fixed schedule). */
        fun phasedPercent(day: Int?): Double? = when (day) {
            null -> null
            1 -> 1.0
            2 -> 2.0
            3 -> 5.0
            4 -> 10.0
            5 -> 20.0
            6 -> 50.0
            else -> if (day >= 7) 100.0 else null
        }
    }
}

data class AppStoreVersionInfo(
    val id: String,
    val versionString: String?,
    val state: String?,
    val createdDate: String?,
    val phasedReleaseId: String?,
    val phasedReleaseState: String?,
    val phasedReleaseDay: Int?,
    val phasedReleaseStart: String?,
) {
    /** States in which the version is on sale or being released to users. */
    val isLive: Boolean get() = state in LIVE_STATES

    companion object {
        val LIVE_STATES = setOf("READY_FOR_SALE", "READY_FOR_DISTRIBUTION", "PROCESSING_FOR_DISTRIBUTION")
    }
}

@Serializable
internal data class VersionsDocument(
    val data: List<VersionResource> = emptyList(),
    val included: List<IncludedResource> = emptyList(),
)

@Serializable
internal data class VersionResource(
    val id: String,
    val attributes: VersionAttributes = VersionAttributes(),
    val relationships: VersionRelationships? = null,
)

@Serializable
internal data class VersionAttributes(
    val versionString: String? = null,
    val appStoreState: String? = null,
    val appVersionState: String? = null,
    val releaseType: String? = null,
    val createdDate: String? = null,
)

@Serializable
internal data class VersionRelationships(val appStoreVersionPhasedRelease: ToOne? = null)

@Serializable
internal data class ToOne(val data: ResourceId? = null)

@Serializable
internal data class ResourceId(val type: String, val id: String)

@Serializable
internal data class IncludedResource(val type: String, val id: String, val attributes: PhasedReleaseAttributes? = null)

@Serializable
data class PhasedReleaseAttributes(
    val phasedReleaseState: String? = null,
    val startDate: String? = null,
    val totalPauseDuration: Int? = null,
    val currentDayNumber: Int? = null,
)

@Serializable
internal data class PhasedReleaseDocument(val data: IncludedResource)

@Serializable
internal data class PhasedReleaseUpdate(val data: Data) {
    @Serializable
    data class Data(
        val type: String = AppStoreConnectApi.PHASED_TYPE,
        val id: String,
        val attributes: Attributes,
    )

    @Serializable
    data class Attributes(@SerialName("phasedReleaseState") val phasedReleaseState: String)
}
