package io.github.diasjakupov.releasewatch

import io.github.diasjakupov.releasewatch.appstore.AppStoreConnectApi
import io.github.diasjakupov.releasewatch.appstore.AppStoreConnectJwt
import io.github.diasjakupov.releasewatch.release.ReleaseService
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AppStoreTest {
    @Test fun `JWT is ES256 with the fields Apple asks for and verifies with the public key`() {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val pem = "-----BEGIN PRIVATE KEY-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(pair.private.encoded) + "\n-----END PRIVATE KEY-----\n"
        val key = AppStoreConnectJwt.parsePrivateKey(pem)
        val jwt = AppStoreConnectJwt("KEY123", "issuer-uuid", key)
        val now = Instant.parse("2026-12-18T10:00:00Z")
        val token = jwt.sign(now, now.plusSeconds(900))
        val (h, p, s) = token.split(".")
        val dec = Base64.getUrlDecoder()
        val header = Json.parseToJsonElement(dec.decode(h).decodeToString()).jsonObject
        val payload = Json.parseToJsonElement(dec.decode(p).decodeToString()).jsonObject
        assertEquals("ES256", header["alg"]!!.jsonPrimitive.content)
        assertEquals("KEY123", header["kid"]!!.jsonPrimitive.content)
        assertEquals("issuer-uuid", payload["iss"]!!.jsonPrimitive.content)
        assertEquals("appstoreconnect-v1", payload["aud"]!!.jsonPrimitive.content)
        assertEquals(900, payload["exp"]!!.jsonPrimitive.long - payload["iat"]!!.jsonPrimitive.long)
        val sig = dec.decode(s)
        assertEquals(64, sig.size) // raw r||s, not DER
        val verifier = Signature.getInstance("SHA256withECDSAinP1363Format").apply {
            initVerify(pair.public); update("$h.$p".toByteArray())
        }
        assertTrue(verifier.verify(sig))
    }

    @Test fun `versions parse the phased release and the newest live version wins`() = runTest {
        val server = FakeServer { _ ->
            json("""{"data":[
              {"id":"v2","attributes":{"versionString":"3.3.0","appVersionState":"PREPARE_FOR_SUBMISSION","createdDate":"2026-12-17T00:00:00Z"}},
              {"id":"v1","attributes":{"versionString":"3.2.0","appStoreState":"READY_FOR_SALE","createdDate":"2026-12-10T00:00:00Z"},
               "relationships":{"appStoreVersionPhasedRelease":{"data":{"type":"appStoreVersionPhasedReleases","id":"pr1"}}}}],
              "included":[{"type":"appStoreVersionPhasedReleases","id":"pr1","attributes":{"phasedReleaseState":"ACTIVE","currentDayNumber":4}}]}""")
        }
        val versions = AppStoreConnectApi(server.client, fakeTokens).versions("6400000000")
        assertEquals(listOf("3.3.0", "3.2.0"), versions.map { it.versionString })
        val status = ReleaseService.iosStatusFrom("plimm", versions)
        assertEquals("3.2.0", status.version)
        assertEquals("ACTIVE", status.phasedReleaseState)
        assertEquals(10.0, status.rolloutPercent) // day 4 of Apple's 1, 2, 5, 10, 20, 50, 100
        assertTrue(server.seen.single().url.contains("include=appStoreVersionPhasedRelease"))
    }
}
