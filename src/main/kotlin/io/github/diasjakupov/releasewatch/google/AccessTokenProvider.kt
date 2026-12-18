package io.github.diasjakupov.releasewatch.google

import com.google.auth.oauth2.GoogleCredentials
import com.google.auth.oauth2.ServiceAccountCredentials
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path

/** Gives a bearer token for one API. Tests swap in a fake. */
fun interface AccessTokenProvider {
    suspend fun token(): String
}

object GoogleScopes {
    const val FIREBASE_READ = "https://www.googleapis.com/auth/cloud-platform.read-only"
    const val FIREBASE = "https://www.googleapis.com/auth/firebase"
    const val PLAY_REPORTING = "https://www.googleapis.com/auth/playdeveloperreporting"
    const val ANDROID_PUBLISHER = "https://www.googleapis.com/auth/androidpublisher"
}

/**
 * OAuth access tokens from a service account key file, refreshed when they expire.
 * The key never leaves this class and is never logged.
 */
class ServiceAccountTokenProvider(keyFile: Path, scopes: List<String>) : AccessTokenProvider {
    private val credentials: GoogleCredentials = Files.newInputStream(keyFile).use { input ->
        ServiceAccountCredentials.fromStream(input).createScoped(scopes)
    }
    private val lock = Mutex()

    /** The service account's email, safe to show: it names the account but grants nothing. */
    val clientEmail: String? = (credentials as? ServiceAccountCredentials)?.clientEmail

    override suspend fun token(): String = lock.withLock {
        withContext(Dispatchers.IO) {
            credentials.refreshIfExpired()
            credentials.accessToken?.tokenValue ?: error("Google returned no access token")
        }
    }
}
